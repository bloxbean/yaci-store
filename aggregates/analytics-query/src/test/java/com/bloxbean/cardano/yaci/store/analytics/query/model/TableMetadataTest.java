package com.bloxbean.cardano.yaci.store.analytics.query.model;

import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableMetadataTest {

    @Test
    void metadataMatchesExporterPartitionStrategies() {
        assertPartition("cost_model", "DAILY", "date");
        assertPartition("epoch_param", "EPOCH", "epoch");
        assertPartition("gov_epoch_activity", "EPOCH", "epoch");
        assertPartition("unclaimed_reward_rest", "EPOCH", "epoch");
    }

    @Test
    void metadataCoversPreviouslyMissingExporters() {
        assertOptionalPartition("address", "DAILY", "date");
        assertOptionalPartition("epoch", "EPOCH", "epoch");
        assertOptionalPartition("transaction_witness", "DAILY", "date");

        // Not exported: address balances and per-transaction amounts come from address_utxo and tx_input
        assertNull(TableMetadata.forTable("address_balance"));
        assertNull(TableMetadata.forTable("address_tx_amount"));
    }

    @Test
    void govActionProposalTypeHintListsStoredValues() {
        TableMetadata proposal = TableMetadata.forTable("gov_action_proposal");
        assertNotNull(proposal);
        String typeHint = proposal.queryHints().stream()
                .filter(hint -> hint.startsWith("Column 'type' values:"))
                .findFirst()
                .orElseThrow();
        for (GovActionType type : GovActionType.values()) {
            assertTrue(typeHint.contains("'" + type.name() + "'"), type.name());
        }
    }

    private static void assertPartition(String table, String strategy, String column) {
        TableMetadata metadata = TableMetadata.forTable(table);
        assertNotNull(metadata, table);
        assertEquals(strategy, metadata.partitionStrategy(), table);
        assertEquals(column, metadata.partitionColumn(), table);
    }

    private static void assertOptionalPartition(String table, String strategy, String column) {
        assertPartition(table, strategy, column);
        TableMetadata metadata = TableMetadata.forTable(table);
        assertTrue(metadata.description().startsWith("Optional"), table);
        assertTrue(metadata.queryHints().stream()
                .anyMatch(hint -> hint.contains("row count of zero means currently empty")), table);
        assertTrue(metadata.queryHints().stream()
                .anyMatch(hint -> hint.toLowerCase().contains("fallback")), table);
    }
}
