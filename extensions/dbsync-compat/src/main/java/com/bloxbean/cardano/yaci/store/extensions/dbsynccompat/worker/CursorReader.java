package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.OptionalLong;

/**
 * yaci's highest committed block: the block number of its newest {@code cursor_} row (by slot) for this instance's
 * event publisher. yaci writes the cursor in the same transaction as the block, and during its parallel initial
 * sync only after a whole batch is complete, so every block up to it is in yaci's tables.
 */
public class CursorReader {

    private final JdbcTemplate jdbc;
    private final Long eventPublisherId;

    /**
     * Creates a reader over yaci's {@code cursor_} table.
     *
     * @param dataSource       yaci's data source
     * @param eventPublisherId yaci's {@code store.event-publisher-id}; null reads the newest cursor of any publisher
     */
    public CursorReader(DataSource dataSource, Long eventPublisherId) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.eventPublisherId = eventPublisherId;
    }

    /**
     * Reads the block number of the newest {@code cursor_} row.
     *
     * @return yaci's highest committed block; empty while yaci has not committed any block
     */
    public OptionalLong highestBlock() {
        List<Long> blocks = eventPublisherId == null
                ? jdbc.queryForList("SELECT block_number FROM cursor_ ORDER BY slot DESC LIMIT 1", Long.class)
                : jdbc.queryForList("SELECT block_number FROM cursor_ WHERE id = ? ORDER BY slot DESC LIMIT 1",
                Long.class, eventPublisherId);
        return blocks.isEmpty() || blocks.get(0) == null ? OptionalLong.empty() : OptionalLong.of(blocks.get(0));
    }
}
