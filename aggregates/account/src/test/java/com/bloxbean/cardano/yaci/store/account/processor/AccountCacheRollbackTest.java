package com.bloxbean.cardano.yaci.store.account.processor;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.account.domain.AddressBalance;
import com.bloxbean.cardano.yaci.store.account.domain.AddressTxAmount;
import com.bloxbean.cardano.yaci.store.account.service.AccountConfigService;
import com.bloxbean.cardano.yaci.store.account.service.AddressBalanceSnapshotService;
import com.bloxbean.cardano.yaci.store.account.service.MetricCollectorService;
import com.bloxbean.cardano.yaci.store.account.storage.AccountBalanceStorage;
import com.bloxbean.cardano.yaci.store.account.storage.AddressTxAmountStorage;
import com.bloxbean.cardano.yaci.store.account.storage.impl.model.AccountConfigEntity;
import com.bloxbean.cardano.yaci.store.account.util.ConfigIds;
import com.bloxbean.cardano.yaci.store.client.staking.StakingClient;
import com.bloxbean.cardano.yaci.store.client.utxo.UtxoClient;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.common.domain.TxInput;
import com.bloxbean.cardano.yaci.store.common.domain.UtxoKey;
import com.bloxbean.cardano.yaci.store.common.executor.ParallelExecutor;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.RollbackEvent;
import com.bloxbean.cardano.yaci.store.events.internal.PreCommitEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.AddressUtxoEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.TxInputOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static com.bloxbean.cardano.yaci.core.util.Constants.LOVELACE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.lenient;

/**
 * The account processors keep the blocks of a batch in memory until PreCommitEvent. A batch that never gets there, or
 * whose save outlives a restart, must not mix with the blocks that replace it (#1378).
 */
@ExtendWith(MockitoExtension.class)
class AccountCacheRollbackTest {
    private static final String FORK = "addr_fork";
    private static final String CANONICAL = "addr_canonical";
    private static final String FAUCET = "addr_faucet";
    //The input of this tx is not found while its block is processed, only later on PreCommitEvent
    private static final String LATE_INPUT = "late_input";

    @Mock
    private AccountBalanceStorage accountBalanceStorage;
    @Mock
    private AddressTxAmountStorage addressTxAmountStorage;
    @Mock
    private AccountBalanceHistoryCleanupHelper cleanupHelper;
    @Mock
    private UtxoClient utxoClient;
    @Mock
    private UtxoClient retryableUtxoClient;
    @Mock
    private StakingClient stakingClient;
    @Mock
    private AccountConfigService accountConfigService;
    @Mock
    private AddressBalanceSnapshotService snapshotService;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private MetricCollectorService metricCollectorService;
    @Mock
    private EraService eraService;

    private final List<String> savedAddresses = Collections.synchronizedList(new ArrayList<>());
    private final AtomicReference<Runnable> duringNextSave = new AtomicReference<>();
    private AnnotationConfigApplicationContext context;

    @BeforeEach
    void setUp() {
        lenient().when(accountConfigService.getConfig(ConfigIds.LAST_ACCOUNT_BALANCE_PROCESSED_BLOCK))
                .thenReturn(Optional.of(AccountConfigEntity.builder().block(99L).build()));
        lenient().when(utxoClient.getUtxosByIds(anyList()))
                .thenAnswer(invocation -> findUtxos(invocation.getArgument(0), false));
        lenient().when(retryableUtxoClient.getUtxosByIds(anyList()))
                .thenAnswer(invocation -> findUtxos(invocation.getArgument(0), true));
        lenient().doAnswer(invocation -> {
            List<AddressBalance> balances = invocation.getArgument(0);
            return recordSave(balances.stream().map(AddressBalance::getAddress).toList());
        }).when(accountBalanceStorage).saveAddressBalances(anyList());
        lenient().doAnswer(invocation -> {
            List<AddressTxAmount> amounts = invocation.getArgument(0);
            return recordSave(amounts.stream().map(AddressTxAmount::getAddress).toList());
        }).when(addressTxAmountStorage).save(anyList());
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void balancesOfAFailedBatchAreNotSavedAfterARollback() {
        listen(accountBalanceProcessor());

        assertFailedBatchIsDropped();
    }

    @Test
    void txAmountsOfAFailedBatchAreNotSavedAfterARollback() {
        listen(addressTxAmountProcessor());

        assertFailedBatchIsDropped();
    }

    @Test
    void aLateBalanceSaveKeepsTheBlocksAddedAfterARollback() {
        listen(accountBalanceProcessor());

        assertLateSaveKeepsNewBlocks();
    }

    @Test
    void aLateTxAmountSaveKeepsTheBlocksAddedAfterARollback() {
        listen(addressTxAmountProcessor());

        assertLateSaveKeepsNewBlocks();
    }

    private void assertFailedBatchIsDropped() {
        //No PreCommitEvent for these: the batch fails before it
        context.publishEvent(block(100, FORK));
        context.publishEvent(block(101, FORK));

        context.publishEvent(rollbackToBlock99());
        context.publishEvent(block(100, CANONICAL));
        context.publishEvent(preCommit(100));

        assertThat(savedAddresses).containsExactlyInAnyOrder(CANONICAL, CANONICAL + "_late");
    }

    private void assertLateSaveKeepsNewBlocks() {
        //The sync restarts, and adds its first block, while the save of the old session is still running
        duringNextSave.set(() -> {
            context.publishEvent(rollbackToBlock99());
            context.publishEvent(block(100, CANONICAL));
        });
        context.publishEvent(block(100, FORK));
        context.publishEvent(preCommit(100));
        assertThat(savedAddresses).containsExactlyInAnyOrder(FORK, FORK + "_late");

        savedAddresses.clear();
        context.publishEvent(preCommit(100));

        assertThat(savedAddresses).containsExactlyInAnyOrder(CANONICAL, CANONICAL + "_late");
    }

    private AccountBalanceProcessor accountBalanceProcessor() {
        var properties = AccountStoreProperties.builder()
                .balanceAggregationEnabled(true)
                .stakeAddressBalanceEnabled(false)
                .build();
        return new AccountBalanceProcessor(accountBalanceStorage, cleanupHelper, properties, retryableUtxoClient,
                stakingClient, accountConfigService, snapshotService, new ParallelExecutor(), transactionManager,
                metricCollectorService, eraService);
    }

    private AddressTxAmountProcessor addressTxAmountProcessor() {
        var properties = AccountStoreProperties.builder().saveAddressTxAmount(true).build();
        return new AddressTxAmountProcessor(addressTxAmountStorage, utxoClient, retryableUtxoClient, properties);
    }

    //Events go through Spring, so a missing @EventListener fails the tests
    private void listen(Object processor) {
        context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("processor", processor);
        context.refresh();
    }

    private Object recordSave(List<String> addresses) {
        addresses.stream().filter(address -> !FAUCET.equals(address)).forEach(savedAddresses::add);
        Runnable action = duringNextSave.getAndSet(null);
        if (action != null)
            action.run();
        return null;
    }

    private static List<AddressUtxo> findUtxos(List<UtxoKey> keys, boolean includeLate) {
        return keys.stream()
                .filter(key -> includeLate || !LATE_INPUT.equals(key.getTxHash()))
                .map(key -> utxo(FAUCET))
                .toList();
    }

    private static AddressUtxoEvent block(long number, String address) {
        return new AddressUtxoEvent(metadata(number), List.of(
                tx("input", address),
                tx(LATE_INPUT, address + "_late")));
    }

    private static TxInputOutput tx(String inputTxHash, String outputAddress) {
        return TxInputOutput.builder()
                .txHash("tx_" + outputAddress)
                .inputs(List.of(TxInput.builder().txHash(inputTxHash).outputIndex(0).build()))
                .outputs(List.of(utxo(outputAddress)))
                .build();
    }

    private static AddressUtxo utxo(String address) {
        return AddressUtxo.builder()
                .ownerAddr(address)
                .amounts(List.of(Amt.builder().unit(LOVELACE).quantity(BigInteger.TEN).build()))
                .build();
    }

    private static PreCommitEvent preCommit(long block) {
        return new PreCommitEvent(metadata(block));
    }

    private static EventMetadata metadata(long block) {
        return EventMetadata.builder().era(Era.Conway).block(block).slot(block * 20).build();
    }

    private static RollbackEvent rollbackToBlock99() {
        return RollbackEvent.builder().rollbackTo(new Point(99 * 20, "hash99")).build();
    }
}
