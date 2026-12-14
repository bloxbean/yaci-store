package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.RangeProcessor;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Installs the dbsync-compat schema with a Flyway instance of its own: separate location and history table, so
 * yaci-store's migrations and its flyway_schema_history are never touched. yaci's own schema is the datasource's
 * current schema and reaches the migrations as the placeholder {@code yaci}.
 */
@Slf4j
public class SchemaInstaller {

    static final String LOCATION = "classpath:db/dbsync-compat/postgresql";
    static final String HISTORY_TABLE = "dbsync_compat_schema_history";
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-z_][a-z0-9_]{0,62}$");

    private final DataSource dataSource;
    private final DbSyncCompatProperties properties;

    public SchemaInstaller(DataSource dataSource, DbSyncCompatProperties properties) {
        this.dataSource = dataSource;
        this.properties = properties;
    }

    public void install() {
        String schema = requireSafe(properties.getSchema(), "store.dbsync-compat.schema");
        for (String name : properties.getNameHolderIndexes()) {
            requireSafe(name, "store.dbsync-compat.name-holder-indexes");
        }

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String yaciSchema = requireSafe(jdbc.queryForObject("SELECT current_schema()", String.class),
                "the datasource's current schema");

        resetCheckpointOfAFreshSchema(jdbc, schema);

        Flyway.configure()
                .dataSource(dataSource)
                .locations(LOCATION)
                .schemas(schema)
                .defaultSchema(schema)
                .table(HISTORY_TABLE)
                .placeholders(Map.of("schema", schema, "yaci", yaciSchema))
                .load()
                .migrate();

        for (String name : properties.getNameHolderIndexes()) {
            jdbc.execute("CREATE INDEX IF NOT EXISTS " + name + " ON " + schema + ".index_name_holder (x)");
        }
        log.info("dbsync-compat schema '{}' installed over yaci schema '{}', {} name-holder indexes",
                schema, yaciSchema, properties.getNameHolderIndexes().size());
    }

    /**
     * When the schema is about to be installed from scratch (no history table: never installed, or dropped, e.g. after
     * a draft V1), any checkpoint left in yaci's store_state describes side tables that no longer exist: the worker
     * would resume there over empty tables. It is deleted, with the watch list recorded for those tables, so the worker
     * starts from block 1.
     */
    private static void resetCheckpointOfAFreshSchema(JdbcTemplate jdbc, String schema) {
        boolean installed = jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class,
                schema + "." + HISTORY_TABLE);
        boolean hasStoreState = jdbc.queryForObject("SELECT to_regclass('store_state') IS NOT NULL", Boolean.class);
        if (installed || !hasStoreState) {
            return;
        }
        List<Long> blocks = jdbc.queryForList("SELECT block FROM store_state WHERE state_id = ?", Long.class,
                RangeProcessor.STATE_ID);
        if (!blocks.isEmpty()) {
            jdbc.update("DELETE FROM store_state WHERE state_id = ?", RangeProcessor.STATE_ID);
            log.warn("dbsync-compat: schema '{}' is installed from scratch but store_state held a checkpoint at block {}; "
                    + "deleted it, so the worker rebuilds the side tables from block 1", schema, blocks.get(0));
        }
    }

    /** Identifiers go into DDL and SQL text, where they cannot be bound as parameters. */
    public static String requireSafe(String identifier, String what) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe identifier '" + identifier + "' for " + what
                    + ": it must match " + SAFE_IDENTIFIER.pattern());
        }
        return identifier;
    }
}
