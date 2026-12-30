package com.bloxbean.cardano.yaci.store.analytics.exporter;

import com.bloxbean.cardano.yaci.store.analytics.config.AnalyticsStoreProperties;
import com.bloxbean.cardano.yaci.store.analytics.writer.StorageWriter;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TransactionExporterTest {

    /** A snapshot restores the transaction table from this export, so it has to say which rows are sub transactions. */
    @Test
    void exportsTheParentAndPositionOfSubTransactions() throws Exception {
        StorageWriter writer = mock(StorageWriter.class);
        when(writer.getSourceSchema()).thenReturn("source");
        var exporter = new TransactionExporter(writer, null, null, new AnalyticsStoreProperties(), null);
        String sql = exporter.buildQuery(PartitionValue.ofDate(LocalDate.of(2023, 11, 14)), new SlotRange(10, 20));

        List<String> rows = new ArrayList<>();
        try (var conn = DriverManager.getConnection("jdbc:duckdb:"); var st = conn.createStatement()) {
            st.execute("CREATE SCHEMA source");
            st.execute("""
                    CREATE TABLE source.transaction(tx_hash VARCHAR, block_hash VARCHAR, block BIGINT, slot BIGINT,
                        epoch INTEGER, block_time BIGINT, tx_index INTEGER, parent_tx_hash VARCHAR, sub_tx_index INTEGER,
                        fee BIGINT, invalid BOOLEAN, network_id INTEGER, auxiliary_datahash VARCHAR,
                        script_datahash VARCHAR, total_collateral BIGINT, ttl BIGINT, validity_interval_start BIGINT,
                        treasury_donation BIGINT, inputs VARCHAR, outputs VARCHAR, reference_inputs VARCHAR,
                        collateral_inputs VARCHAR, collateral_return VARCHAR, collateral_return_json VARCHAR,
                        required_signers VARCHAR)""");
            st.execute("""
                    INSERT INTO source.transaction (tx_hash, slot, block_time, tx_index, parent_tx_hash, sub_tx_index)
                    VALUES ('child', 10, 1700000000, 3, 'parent', 0), ('parent', 10, 1700000000, 3, NULL, NULL)""");
            // Run the export's SQL locally, with the PostgreSQL table function stubbed.
            st.execute("CREATE MACRO postgres_query(db, sql) AS TABLE SELECT * FROM query(sql)");
            try (var rs = st.executeQuery("SELECT tx_hash, tx_index, parent_tx_hash, sub_tx_index FROM (" + sql + ")")) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3) + " " + rs.getString(4));
                }
            }
        }

        assertThat(rows).containsExactlyInAnyOrder("child 3 parent 0", "parent 3 null null");
    }
}
