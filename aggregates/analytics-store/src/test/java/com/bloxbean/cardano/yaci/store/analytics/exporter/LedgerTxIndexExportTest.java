package com.bloxbean.cardano.yaci.store.analytics.exporter;

import com.bloxbean.cardano.yaci.store.analytics.config.AnalyticsStoreProperties;
import com.bloxbean.cardano.yaci.store.analytics.writer.StorageWriter;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LedgerTxIndexExportTest {

    /** A snapshot restores these tables from the exports, and their readers order rows by ledger_tx_index. */
    @Test
    void everyExportOrderedByLedgerPositionHasIt() {
        StorageWriter writer = mock(StorageWriter.class);
        when(writer.getSourceSchema()).thenReturn("source");
        var properties = new AnalyticsStoreProperties();
        List<AbstractTableExporter> exporters = List.of(
                new StakeRegistrationExporter(writer, null, null, properties, null),
                new DelegationExporter(writer, null, null, properties, null),
                new PoolRegistrationExporter(writer, null, null, properties, null),
                new PoolRetirementExporter(writer, null, null, properties, null),
                new PoolExporter(writer, null, null, properties, null),
                new GovActionProposalExporter(writer, null, null, properties, null),
                new VotingProcedureExporter(writer, null, null, properties, null),
                new CommitteeRegistrationExporter(writer, null, null, properties, null),
                new CommitteeDeRegistrationExporter(writer, null, null, properties, null),
                new DelegationVoteExporter(writer, null, null, properties, null),
                new DRepRegistrationExporter(writer, null, null, properties, null),
                new DRepExporter(writer, null, null, properties, null),
                new Cip68MetadataExporter(writer, null, null, properties, null),
                new Cip113RegistryNodeExporter(writer, null, null, properties, null));

        for (var exporter : exporters) {
            String sql = exporter.buildQuery(PartitionValue.ofDate(LocalDate.of(2023, 11, 14)), new SlotRange(10, 20));
            assertThat(sql).as(exporter.getTableName())
                    .containsPattern("\\b(\\w+)\\.tx_index,\\s+\\1\\.ledger_tx_index,")
                    .doesNotContainIgnoringCase("AS ledger_tx_index");
        }
    }
}
