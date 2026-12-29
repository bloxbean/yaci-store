package com.bloxbean.cardano.yaci.store.staking.processor;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.PoolParams;
import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.core.model.certs.Certificate;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRegistration;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRetirement;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredType;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredential;
import com.bloxbean.cardano.yaci.core.model.certs.StakeDelegation;
import com.bloxbean.cardano.yaci.core.model.certs.StakeDeregistration;
import com.bloxbean.cardano.yaci.core.model.certs.StakePoolId;
import com.bloxbean.cardano.yaci.core.model.certs.StakeRegistration;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.service.CursorService;
import com.bloxbean.cardano.yaci.store.core.service.publisher.ShelleyBlockEventPublisher;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.staking.domain.Pool;
import com.bloxbean.cardano.yaci.store.staking.domain.PoolDetails;
import com.bloxbean.cardano.yaci.store.staking.domain.PoolStatusType;
import com.bloxbean.cardano.yaci.store.staking.service.DepositParamService;
import com.bloxbean.cardano.yaci.store.staking.storage.PoolCertificateStorageReader;
import com.bloxbean.cardano.yaci.store.staking.storage.PoolStorage;
import com.bloxbean.cardano.yaci.store.staking.storage.PoolStorageReader;
import com.bloxbean.cardano.yaci.store.staking.storage.StakingCertificateStorageReader;
import com.bloxbean.cardano.yaci.store.staking.storage.impl.model.DelegationEntity;
import com.bloxbean.cardano.yaci.store.staking.storage.impl.repository.DelegationRepository;
import com.bloxbean.cardano.yaci.store.staking.storage.impl.repository.PoolRegistrationRepository;
import com.bloxbean.cardano.yaci.store.staking.storage.impl.repository.PoolRetirementRepository;
import com.bloxbean.cardano.yaci.store.staking.storage.impl.repository.PoolStatusRepository;
import com.bloxbean.cardano.yaci.store.staking.storage.impl.repository.StakeRegistrationRepository;
import org.jooq.conf.RenderQuotedNames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jooq.autoconfigure.DefaultConfigurationCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A sub-transaction and its parent have the same tx_index and act on the same stake address or pool. The
 * sub-transaction's certificate has the higher cert_index, so only ledger_tx_index tells that the parent comes last.
 */
@SpringBootTest
@Import(SubTransactionCertificatesIT.JooqTestConfig.class)
class SubTransactionCertificatesIT {
    private static final int EPOCH = 100;
    private static final long SLOT = 5_000L;
    private static final String POOL_1 = "11".repeat(28);
    private static final String POOL_2 = "22".repeat(28);
    private static final StakeCredential FILLER = credential("ff");
    private static final StakeCredential STAKE = credential("aa");
    private static final String REWARD_ACCOUNT = "e0" + "aa".repeat(28);

    @Autowired
    private ApplicationEventPublisher publisher;
    @Autowired
    private StakingCertificateStorageReader certificates;
    @Autowired
    private PoolCertificateStorageReader poolCertificates;
    @Autowired
    private PoolStorage poolStorage;
    @Autowired
    private PoolStorageReader poolStorageReader;
    @Autowired
    private DelegationRepository delegations;
    @Autowired
    private StakeRegistrationRepository stakeRegistrations;
    @Autowired
    private PoolRegistrationRepository poolRegistrations;
    @Autowired
    private PoolRetirementRepository poolRetirements;
    @Autowired
    private PoolStatusRepository pools;
    @MockitoBean
    private DepositParamService depositParamService;

    @BeforeEach
    void setUp() {
        List.of(delegations, stakeRegistrations, poolRegistrations, poolRetirements, pools).forEach(r -> r.deleteAll());
        when(depositParamService.getPoolDeposit(anyInt())).thenReturn(BigInteger.valueOf(500_000_000L));
        when(depositParamService.getKeyDeposit(anyInt())).thenReturn(BigInteger.valueOf(2_000_000L));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theCertificatesOfABlockAreStoredInLedgerOrderAndAReplayChangesNothing(boolean parallel) {
        List<Transaction> block = List.of(
                transaction("X", true, List.of(body("C0", delegation(POOL_1))), delegation(POOL_1)),
                parent("B", List.of(body("C1"), body("C2", new StakeRegistration(FILLER), delegation(POOL_1)),
                        body("C3", delegation(POOL_1))), delegation(POOL_2)),
                parent("D", List.of(), delegation(POOL_1)));

        publish(SLOT, block, parallel);
        var stored = delegationRows();
        publish(SLOT, block, parallel);

        assertThat(stored).extracting(DelegationEntity::getTxHash, DelegationEntity::getTxIndex,
                        DelegationEntity::getLedgerTxIndex, DelegationEntity::getCertIndex, DelegationEntity::getPoolId)
                .containsExactly(tuple("C2", 1, 2, 1L, POOL_1), tuple("C3", 1, 3, 0L, POOL_1),
                        tuple("B", 1, 4, 0L, POOL_2), tuple("D", 2, 5, 0L, POOL_1));
        assertThat(delegationRows()).usingRecursiveFieldByFieldElementComparatorIgnoringFields("updateDateTime")
                .isEqualTo(stored);
        assertThat(stakeRegistrations.findAll()).singleElement()
                .satisfies(row -> assertThat(row.getLedgerTxIndex()).isEqualTo(2));
    }

    @Test
    void theLatestDelegationIsTheParents() {
        publishChildThenParent(new Certificate[]{new StakeRegistration(FILLER), delegation(POOL_1)},
                delegation(POOL_2));

        assertThat(certificates.getLatestDelegationByAddress(address()).orElseThrow().getPoolId()).isEqualTo(POOL_2);
    }

    @Test
    void anAddressTheParentDeregistersIsNotRegistered() {
        publishChildThenParent(new Certificate[]{delegation(POOL_1), new StakeRegistration(STAKE)},
                new StakeDeregistration(STAKE));

        assertThat(certificates.getRegistrationByStakeAddress(address(), SLOT).orElseThrow().getTxHash()).isEqualTo("B");
        assertThat(certificates.getRegisteredStakeAddresses(EPOCH, 0, 10)).isEmpty();
    }

    @Test
    void aPointerSharedByAChildAndItsParentResolvesToTheParent() {
        publishChildThenParent(new Certificate[]{new StakeRegistration(STAKE)}, new StakeRegistration(FILLER));

        assertThat(certificates.getRegistrationByPointer(SLOT, 0, 0).orElseThrow().getTxHash()).isEqualTo("B");
    }

    @Test
    void aPoolTheParentRegistersAgainStaysActive() {
        publish(SLOT - 1000, List.of(parent("A", List.of(), poolRegistration(POOL_1, 1))), false);
        publishChildThenParent(new Certificate[]{new StakeRegistration(FILLER), new PoolRetirement(POOL_1, EPOCH + 1)},
                poolRegistration(POOL_1, 2));

        assertThat(poolStorage.findRetiringPools(EPOCH + 1)).isEmpty();
        assertThat(poolStorage.findActivePools(EPOCH + 1)).extracting(Pool::getPoolId).containsExactly(POOL_1);
    }

    @Test
    void theRetirementOfTheParentReplacesTheOneOfItsChild() {
        publish(SLOT - 1000, List.of(parent("A", List.of(), poolRegistration(POOL_1, 1))), false);
        publishChildThenParent(new Certificate[]{new StakeRegistration(FILLER), new PoolRetirement(POOL_1, EPOCH + 1)},
                new PoolRetirement(POOL_1, EPOCH + 2));

        assertThat(poolStorage.findRetiringPools(EPOCH + 1)).isEmpty();
        assertThat(poolStorage.findRetiringPools(EPOCH + 2)).extracting(Pool::getTxHash).containsExactly("B");
        assertThat(poolStorage.findRecentPoolRetirement(POOL_1, EPOCH + 2).orElseThrow().getTxHash()).isEqualTo("B");
        assertThat(poolCertificates.getRetiringPools(EPOCH + 1)).isEmpty();
        assertThat(poolCertificates.getRetiringPools(EPOCH + 2)).extracting(retirement -> retirement.getTxHash()).containsExactly("B");
    }

    @Test
    void aPoolRegisteredByAChildIsUpdatedByItsParent() {
        publishChildThenParent(new Certificate[]{new StakeRegistration(FILLER), poolRegistration(POOL_1, 1)},
                poolRegistration(POOL_1, 2));

        assertThat(pools.findAll()).extracting(p -> p.getTxHash(), p -> p.getStatus())
                .containsExactlyInAnyOrder(tuple("C", PoolStatusType.REGISTRATION), tuple("B", PoolStatusType.UPDATE));
        assertThat(poolRegistrations.findRecentPoolRegistrationByEpoch(POOL_1, EPOCH).orElseThrow().getTxHash()).isEqualTo("B");
        assertThat(poolStorageReader.getLatestPoolUpdateDetails(List.of(POOL_1), EPOCH)).extracting(PoolDetails::getPledge)
                .containsExactly(BigInteger.TWO);
        assertThat(poolStorageReader.getPoolDetails(List.of(POOL_1), EPOCH + 5)).extracting(PoolDetails::getPledge)
                .containsExactly(BigInteger.TWO);
    }

    @Test
    void aPoolIsActiveWithTheUpdateOfTheParent() {
        publish(SLOT - 1000, List.of(parent("A", List.of(), poolRegistration(POOL_1, 1))), false);
        publishChildThenParent(new Certificate[]{new StakeRegistration(FILLER), poolRegistration(POOL_1, 2)},
                poolRegistration(POOL_1, 3));

        assertThat(poolStorage.findRecentPoolUpdate(POOL_1, EPOCH).orElseThrow().getTxHash()).isEqualTo("B");
        assertThat(poolStorage.findActivePools(EPOCH)).extracting(Pool::getTxHash).containsExactly("B");
    }

    @Test
    void theRegistrationOfTheParentIsNotBeforeItself() {
        publishChildThenParent(new Certificate[]{new StakeRegistration(FILLER)}, poolRegistration(POOL_1, 1));

        assertThat(poolStorage.findRecentPoolRegistration(POOL_1, EPOCH).orElseThrow().getLedgerTxIndex()).isEqualTo(1);
        assertThat(poolStorage.findRecentPoolRegistrationBefore(POOL_1, EPOCH, SLOT, 1, 0)).isEmpty();
    }

    private void publishChildThenParent(Certificate[] child, Certificate parent) {
        publish(SLOT, List.of(parent("B", List.of(body("C", child)), parent)), false);
    }

    private void publish(long slot, List<Transaction> transactions, boolean parallel) {
        Block block = mock(Block.class);
        when(block.getHeader()).thenReturn(mock(BlockHeader.class));
        var metadata = EventMetadata.builder().era(Era.Conway).epochNumber(EPOCH).slot(slot).block(slot).blockHash("block-" + slot).build();
        try (ExecutorService blocks = Executors.newSingleThreadExecutor(); ExecutorService events = Executors.newFixedThreadPool(3)) {
            var blockPublisher = new ShelleyBlockEventPublisher(blocks, events, publisher, mock(CursorService.class),
                    StoreProperties.builder().blocksBatchSize(100).blocksPartitionSize(15).processingThreadsTimeout(1).build());
            if (parallel) {
                blockPublisher.publishBlockEventsInParallel(metadata, block, transactions);
                blockPublisher.processBlocksInParallel();
            } else {
                blockPublisher.publishBlockEvents(metadata, block, transactions);
            }
        }
    }

    private List<DelegationEntity> delegationRows() {
        return delegations.findAll().stream()
                .sorted(Comparator.comparing(DelegationEntity::getLedgerTxIndex)).toList();
    }

    private String address() {
        return new Address(HexUtil.decodeHexString(REWARD_ACCOUNT)).toBech32();
    }

    private static Transaction parent(String txHash, List<TransactionBody> children, Certificate... certificates) {
        return transaction(txHash, false, children, certificates);
    }

    private static Transaction transaction(String txHash, boolean invalid, List<TransactionBody> children,
                                           Certificate... certificates) {
        var subTransactions = children.stream()
                .map(child -> SubTransaction.builder().body(child).witnesses(new Witnesses()).build()).toList();
        return Transaction.builder().txHash(txHash).invalid(invalid).witnesses(new Witnesses())
                .body(body(txHash, certificates).toBuilder().subTransactions(subTransactions).build())
                .build();
    }

    private static TransactionBody body(String txHash, Certificate... certificates) {
        return TransactionBody.builder().txHash(txHash).inputs(Set.of()).outputs(List.of())
                .certificates(new ArrayList<>(List.of(certificates))).build();
    }

    private static StakeCredential credential(String hexByte) {
        return new StakeCredential(StakeCredType.ADDR_KEYHASH, hexByte.repeat(28));
    }

    private static StakeDelegation delegation(String poolId) {
        return new StakeDelegation(STAKE, StakePoolId.fromHexPoolId(poolId));
    }

    private static PoolRegistration poolRegistration(String poolId, long pledge) {
        return new PoolRegistration(PoolParams.builder().operator(poolId).vrfKeyHash("33".repeat(32))
                .pledge(BigInteger.valueOf(pledge)).cost(BigInteger.ONE).margin(new UnitInterval(BigInteger.ONE, BigInteger.TEN))
                .rewardAccount(REWARD_ACCOUNT).poolOwners(Set.of("aa".repeat(28))).relays(List.of()).build());
    }

    @TestConfiguration
    static class JooqTestConfig {
        @Bean
        DefaultConfigurationCustomizer jooqSettings() {
            return configuration -> configuration.settings().withRenderQuotedNames(RenderQuotedNames.NEVER);
        }
    }
}
