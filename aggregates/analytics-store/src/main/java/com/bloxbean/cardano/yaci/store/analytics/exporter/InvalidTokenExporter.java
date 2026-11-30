package com.bloxbean.cardano.yaci.store.analytics.exporter;

import com.bloxbean.cardano.yaci.store.adapot.job.storage.AdaPotJobStorage;
import com.bloxbean.cardano.yaci.store.analytics.config.AnalyticsStoreProperties;
import com.bloxbean.cardano.yaci.store.analytics.state.ExportStateService;
import com.bloxbean.cardano.yaci.store.analytics.writer.StorageWriter;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;

/**
 * Exporter for the assets extension's records of dropped or unusable CIP-68 and CIP-113 items found on chain.
 *
 * Only rows with a slot are exported. CIP-26 items come from the off-chain registry and have no slot: a
 * restored store fetches that registry again and records them anew.
 *
 * Only registered when the assets extension is enabled, because the table exists only then.
 *
 * Partitioning: DAILY (date=yyyy-MM-dd)
 * Source: invalid_token table
 * Output: invalid_token/date=yyyy-MM-dd/data.parquet
 */
@Service
@Slf4j
@ConditionalOnExpression("${yaci.store.analytics.enabled:false} and ${store.assets.ext.enabled:false}")
public class InvalidTokenExporter extends AbstractTableExporter {

    public InvalidTokenExporter(
            StorageWriter storageWriter,
            ExportStateService stateService,
            EraService eraService,
            AnalyticsStoreProperties properties,
            AdaPotJobStorage adaPotJobStorage) {
        super(storageWriter, stateService, eraService, properties, adaPotJobStorage);
    }

    @Override
    public String getTableName() {
        return "invalid_token";
    }

    @Override
    public PartitionStrategy getPartitionStrategy() {
        return PartitionStrategy.DAILY;
    }

    @Override
    public String getPartitionColumn() {
        return "block_date";
    }

    @Override
    protected String buildQuery(PartitionValue partition, SlotRange slotRange) {
        String schema = getSourceSchema();
        String dateStr = ((PartitionValue.DatePartition) partition).date().toString();
        return String.format("""
            SELECT * FROM postgres_query('source_db', '
                SELECT
                    t.id,
                    t.standard,
                    t.combined_with,
                    t.reason_code,
                    t.reason,
                    t.policy_id,
                    t.asset_name,
                    t.subject,
                    t.slot,
                    t.tx_hash,
                    t.tx_index,
                    t.output_index,
                    t.origin,
                    t.details::text as details,
                    t.first_seen_at,
                    CAST(''%s'' AS DATE) as block_date
                FROM %s.invalid_token t
                WHERE t.slot >= %d
                  AND t.slot < %d
                ORDER BY t.slot, t.id
            ')
            """,
            dateStr, schema,
            slotRange.startSlot(),
            slotRange.endSlot()
        );
    }
}
