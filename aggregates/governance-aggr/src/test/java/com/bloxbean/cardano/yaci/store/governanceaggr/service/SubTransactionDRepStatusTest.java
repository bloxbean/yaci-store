package com.bloxbean.cardano.yaci.store.governanceaggr.service;

import com.bloxbean.cardano.client.governance.GovId;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.store.api.governanceaggr.service.GovernanceStatsService;
import com.bloxbean.cardano.yaci.store.blocks.storage.BlockStorage;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.api.governanceaggr.dto.DRepDetailsDto;
import com.bloxbean.cardano.yaci.store.api.governanceaggr.dto.DRepStatus;
import com.bloxbean.cardano.yaci.store.governanceaggr.storage.impl.DRepStorageReaderImpl;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.RenderQuotedNames;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** A sub-transaction registers a DRep in its second certificate, and its parent unregisters it in its first. */
class SubTransactionDRepStatusTest {
    private static final int EPOCH = 100;
    private static final String DREP_HASH = "dd".repeat(28);
    private static final String DREP_ID = GovId.drepFromKeyHash(HexUtil.decodeHexString(DREP_HASH));

    private JdbcTemplate jdbc;
    private DSLContext dsl;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/store/h2").outOfOrder(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        dsl = DSL.using(dataSource, SQLDialect.H2, new Settings().withRenderQuotedNames(RenderQuotedNames.NEVER));
        dRep("child", 0, 1, "REGISTERED");
        dRep("parent", 1, 0, "RETIRED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theDRepIsRetired(boolean withDRepDistribution) {
        if (withDRepDistribution) {
            jdbc.update("insert into drep_dist(drep_hash, drep_type, drep_id, amount, epoch, active_until) values (?, 'ADDR_KEYHASH', ?, 5, ?, 200)",
                    DREP_HASH, DREP_ID, EPOCH);
        }

        var reader = new DRepStorageReaderImpl(dsl);
        assertThat(reader.getDReps(EPOCH, 0, 10, Order.asc)).extracting(DRepDetailsDto::getStatus).containsExactly(DRepStatus.RETIRED);
        assertThat(reader.getDRepDetailsByDRepId(DREP_ID, EPOCH).orElseThrow().getStatus()).isEqualTo(DRepStatus.RETIRED);

        var stats = new GovernanceStatsService(dsl, mock(BlockStorage.class)).getGovernanceStats(EPOCH).orElseThrow().getDrepStats();
        assertThat(stats.getRetiredDreps()).isEqualTo(1);
        assertThat(stats.getActiveDreps()).isZero();
    }

    private void dRep(String txHash, int ledgerTxIndex, int certIndex, String status) {
        jdbc.update("insert into drep(drep_id, drep_hash, tx_hash, cert_index, tx_index, ledger_tx_index, deposit, status, epoch, registration_slot, slot) "
                + "values (?, ?, ?, ?, 0, ?, 500, ?, ?, 5000, 5000)", DREP_ID, DREP_HASH, txHash, certIndex, ledgerTxIndex, status, EPOCH);
    }
}
