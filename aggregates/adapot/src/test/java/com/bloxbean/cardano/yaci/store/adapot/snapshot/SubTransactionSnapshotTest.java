package com.bloxbean.cardano.yaci.store.adapot.snapshot;

import com.bloxbean.cardano.yaci.store.adapot.AdaPotProperties;
import com.bloxbean.cardano.yaci.store.adapot.storage.PartitionManager;
import com.bloxbean.cardano.yaci.store.adapot.service.StakeRegistrationService;
import com.bloxbean.cardano.yaci.store.staking.service.DepositParamService;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.conf.RenderQuotedNames;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigInteger;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A sub-transaction (tx C, ledger position 0) and its parent (tx B, position 1) have the same tx_index and act on the
 * same stake address. The sub-transaction's certificate has the higher cert_index, so only ledger_tx_index tells that
 * the parent comes last.
 */
class SubTransactionSnapshotTest {
    private static final int EPOCH = 100;
    private static final long SLOT = 5_000L;

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/store/h2").outOfOrder(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void theStakeSnapshotUsesTheDelegationOfTheParent() {
        delegation("C", 0, 1, "pool1");
        delegation("B", 1, 0, "pool2");

        takeStakeSnapshot();

        assertThat(jdbc.queryForList("select pool_id from epoch_stake", String.class)).containsExactly("pool2");
    }

    @Test
    void theStakeSnapshotLeavesOutAnAddressTheParentDeregisters() {
        delegation("C", 0, 1, "pool1");
        stakeRegistration("B", 1, 0, "STAKE_DEREGISTRATION", null);

        takeStakeSnapshot();

        assertThat(jdbc.queryForList("select pool_id from epoch_stake", String.class)).isEmpty();
    }

    @Test
    void anAddressTheParentRegistersAgainIsNotDeregistered() {
        stakeRegistration("C", 0, 1, "STAKE_DEREGISTRATION", null);
        stakeRegistration("B", 1, 0, "STAKE_REGISTRATION", 2_000_000L);

        var dsl = DSL.using(dataSource, SQLDialect.H2, new Settings().withRenderQuotedNames(RenderQuotedNames.NEVER));
        assertThat(new StakeRegistrationService(dsl).getDeregisteredAccountsInEpoch(EPOCH, SLOT + 1)).isEmpty();
    }

    @Test
    void theRefundOfTheParentIsTheDepositOfItsSubTransaction() {
        stakeRegistration("C", 0, 1, "STAKE_REGISTRATION", 2_000_000L);
        stakeRegistration("B", 1, 0, "STAKE_DEREGISTRATION", null);

        var service = new DepositSnapshotService(new NamedParameterJdbcTemplate(dataSource),
                mock(DepositParamService.class), mock(ApplicationEventPublisher.class));
        assertThat(service.getNetStakeDepositInEpoch(EPOCH)).isEqualTo(BigInteger.ZERO);
    }

    private void takeStakeSnapshot() {
        new StakeSnapshotService(new NamedParameterJdbcTemplate(dataSource), new AdaPotProperties(), mock(PartitionManager.class))
                .takeStakeSnapshot(EPOCH);
    }

    private void delegation(String txHash, int ledgerTxIndex, int certIndex, String poolId) {
        jdbc.update("insert into delegation(tx_hash, cert_index, tx_index, ledger_tx_index, credential, pool_id, address, epoch, slot) "
                + "values (?, ?, 0, ?, 'cred', ?, 'stake1', ?, ?)", txHash, certIndex, ledgerTxIndex, poolId, EPOCH, SLOT);
    }

    private void stakeRegistration(String txHash, int ledgerTxIndex, int certIndex, String type, Long deposit) {
        jdbc.update("insert into stake_registration(tx_hash, cert_index, tx_index, ledger_tx_index, credential, type, deposit, address, epoch, slot) "
                + "values (?, ?, 0, ?, 'cred', ?, ?, 'stake1', ?, ?)", txHash, certIndex, ledgerTxIndex, type, deposit, EPOCH, SLOT);
    }
}
