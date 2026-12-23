package com.bloxbean.cardano.yaci.store.account.scheduler;

import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.account.config.JooqTestConfig;
import com.bloxbean.cardano.yaci.store.account.service.StakeBalanceCleanupLimitProvider;
import com.bloxbean.cardano.yaci.store.common.domain.Cursor;
import com.bloxbean.cardano.yaci.store.common.service.CursorService;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest
@Import({JooqTestConfig.class})
@TestPropertySource(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/store/h2",
        "spring.flyway.out-of-order=true",
        "spring.datasource.url=jdbc:h2:mem:pruningdb",
        "spring.datasource.username=sa",
        "spring.datasource.password=password"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
//Pruning deletes in its own REQUIRES_NEW transactions, so the test data must be committed
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BalancePruningServiceTest {
    private static final long CUTOFF = 1000;

    @Autowired
    private DSLContext dsl;

    @Autowired
    private Flyway flyway;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private CursorService cursorService;
    private ObjectProvider<StakeBalanceCleanupLimitProvider> limitProvider;
    private BalancePruningService pruningService;

    @BeforeAll
    void migrate() {
        flyway.migrate();
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        dsl.execute("delete from address_balance");
        dsl.execute("delete from stake_address_balance");
        var properties = new AccountStoreProperties();
        cursorService = mock(CursorService.class);
        when(cursorService.getCursor()).thenReturn(Optional.of(
                Cursor.builder().slot(CUTOFF + properties.getBalanceCleanupSlotCount()).build()));
        limitProvider = mock(ObjectProvider.class);
        pruningService = new BalancePruningService(cursorService, null, properties, dsl, transactionManager, limitProvider);
    }

    @Test
    void addressBalance_keepsLatestSettledRow_whenOnlyNewerRowIsInRollbackWindow() {
        insertAddressBalance("addr_x", 500);
        insertAddressBalance("addr_x", 1500); //still inside the rollback window

        pruningService.performAddressBalanceDelete(CUTOFF);

        assertThat(addressBalanceSlots("addr_x")).containsExactly(500L, 1500L);
    }

    @Test
    void addressBalance_deletesOlderRows_butKeepsLatestSettledRow() {
        insertAddressBalance("addr_x", 300);
        insertAddressBalance("addr_x", 500);
        insertAddressBalance("addr_x", 900);
        insertAddressBalance("addr_x", 1500);

        pruningService.performAddressBalanceDelete(CUTOFF);

        assertThat(addressBalanceSlots("addr_x")).containsExactly(900L, 1500L);
    }

    @Test
    void addressBalance_keepsRowAtCutoff_andDeletesOlderRows() {
        insertAddressBalance("addr_x", 500);
        insertAddressBalance("addr_x", CUTOFF);
        insertAddressBalance("addr_x", 1500);

        pruningService.performAddressBalanceDelete(CUTOFF);

        assertThat(addressBalanceSlots("addr_x")).containsExactly(CUTOFF, 1500L);
    }

    @Test
    void stakeAddressBalance_keepsLatestSettledRow_whenOnlyNewerRowIsInRollbackWindow() {
        insertStakeAddressBalance("stake_x", 500);
        insertStakeAddressBalance("stake_x", 1500);

        pruningService.performStakeAddressBalanceDelete(CUTOFF);

        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(500L, 1500L);
    }

    @Test
    void stakeAddressBalance_deletesOlderRows_butKeepsLatestSettledRow() {
        insertStakeAddressBalance("stake_x", 300);
        insertStakeAddressBalance("stake_x", 500);
        insertStakeAddressBalance("stake_x", 900);
        insertStakeAddressBalance("stake_x", 1500);

        pruningService.performStakeAddressBalanceDelete(CUTOFF);

        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(900L, 1500L);
    }

    @Test
    void stakeAddressBalance_keepsRowAtCutoff_andDeletesOlderRows() {
        insertStakeAddressBalance("stake_x", 500);
        insertStakeAddressBalance("stake_x", CUTOFF);
        insertStakeAddressBalance("stake_x", 1500);

        pruningService.performStakeAddressBalanceDelete(CUTOFF);

        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(CUTOFF, 1500L);
    }

    @Test
    void pruning_keepsStakeRowNeededByLaterSnapshot_whenLimitIsBehindSync() {
        when(limitProvider.getIfAvailable()).thenReturn(() -> 599);
        insertStakeAddressBalance("stake_x", 300);
        insertStakeAddressBalance("stake_x", 500); //latest row at or before the limit
        insertStakeAddressBalance("stake_x", 600); //first slot after the limit
        insertStakeAddressBalance("stake_x", 900);
        insertAddressBalance("addr_x", 500);
        insertAddressBalance("addr_x", 900);

        pruningService.deleteAddressBalance();

        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(500L, 600L, 900L);
        assertThat(addressBalanceSlots("addr_x")).containsExactly(900L);
    }

    @Test
    void pruning_deletesNoStakeRow_whenNothingCanBeDeletedYet() {
        when(limitProvider.getIfAvailable()).thenReturn(() -> -1);
        insertStakeAddressBalance("stake_x", 500);
        insertStakeAddressBalance("stake_x", 900);
        insertAddressBalance("addr_x", 500);
        insertAddressBalance("addr_x", 900);

        pruningService.deleteAddressBalance();

        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(500L, 900L);
        assertThat(addressBalanceSlots("addr_x")).containsExactly(900L);
    }

    @Test
    void pruning_usesSyncCutoffForStakeRows_whenLimitIsAheadOrAbsent() {
        insertStakeAddressBalance("stake_x", 500);
        insertStakeAddressBalance("stake_x", 900);
        insertStakeAddressBalance("stake_x", 1500);
        insertStakeAddressBalance("stake_x", 1600);
        when(limitProvider.getIfAvailable()).thenReturn(() -> 5000);

        pruningService.deleteAddressBalance();
        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(900L, 1500L, 1600L);

        insertStakeAddressBalance("stake_x", 500);
        when(limitProvider.getIfAvailable()).thenReturn(null);

        pruningService.deleteAddressBalance();
        assertThat(stakeAddressBalanceSlots("stake_x")).containsExactly(900L, 1500L, 1600L);
    }

    private void insertAddressBalance(String address, long slot) {
        dsl.execute("insert into address_balance (address, unit, slot, quantity) values (?, 'lovelace', ?, 100)", address, slot);
    }

    private void insertStakeAddressBalance(String address, long slot) {
        dsl.execute("insert into stake_address_balance (address, slot, quantity) values (?, ?, 100)", address, slot);
    }

    private List<Long> addressBalanceSlots(String address) {
        return dsl.fetch("select slot from address_balance where address = ? order by slot", address)
                .getValues(0, Long.class);
    }

    private List<Long> stakeAddressBalanceSlots(String address) {
        return dsl.fetch("select slot from stake_address_balance where address = ? order by slot", address)
                .getValues(0, Long.class);
    }
}
