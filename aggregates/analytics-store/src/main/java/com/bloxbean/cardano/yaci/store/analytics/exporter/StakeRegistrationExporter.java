package com.bloxbean.cardano.yaci.store.analytics.exporter;

import com.bloxbean.cardano.yaci.store.adapot.job.storage.AdaPotJobStorage;
import com.bloxbean.cardano.yaci.store.analytics.config.AnalyticsStoreProperties;
import com.bloxbean.cardano.yaci.store.analytics.state.ExportStateService;
import com.bloxbean.cardano.yaci.store.analytics.writer.StorageWriter;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Exporter for stake registrations.
 *
 * Partitioning: DAILY (date=yyyy-MM-dd)
 * Source: stake_registration table
 * Output: stake_registration/date=2024-01-15/data.parquet
 */
@Service
@Slf4j
@ConditionalOnProperty(prefix = "yaci.store.analytics", name = "enabled", havingValue = "true")
public class StakeRegistrationExporter extends AbstractTableExporter {

    public StakeRegistrationExporter(
            StorageWriter storageWriter,
            ExportStateService stateService,
            EraService eraService,
            AnalyticsStoreProperties properties,
            AdaPotJobStorage adaPotJobStorage) {
        super(storageWriter, stateService, eraService, properties, adaPotJobStorage);
    }

    @Override
    public String getTableName() {
        return "stake_registration";
    }

    @Override
    public PartitionStrategy getPartitionStrategy() {
        return PartitionStrategy.DAILY;
    }

    @Override
    protected String buildQuery(PartitionValue partition, SlotRange slotRange) {
        String schema = getSourceSchema();
        return String.format("""
            SELECT * FROM postgres_query('source_db', '
                SELECT
                    sr.tx_hash,
                    sr.cert_index,
                    sr.tx_index,
                    sr.ledger_tx_index,
                    sr.credential,
                    sr.cred_type,
                    sr.type,
                    sr.address,
                    sr.deposit,
                    sr.epoch,
                    sr.slot,
                    sr.block_hash,
                    sr.block,
                    to_timestamp(COALESCE(sr.block_time, 0)) as block_time
                FROM %s.stake_registration sr
                WHERE sr.slot >= %d
                  AND sr.slot < %d
                ORDER BY sr.slot
            ')
            """,
            schema,
            slotRange.startSlot(),
            slotRange.endSlot()
        );
    }
}

