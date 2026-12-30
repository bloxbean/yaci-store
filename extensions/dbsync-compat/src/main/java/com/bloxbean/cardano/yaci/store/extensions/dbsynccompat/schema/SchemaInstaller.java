package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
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

    /**
     * Creates an installer for one data source.
     *
     * @param dataSource yaci's data source; its current schema is passed to the migrations as {@code yaci}
     * @param properties supplies the target schema and the name-holder index names
     */
    public SchemaInstaller(DataSource dataSource, DbSyncCompatProperties properties) {
        this.dataSource = dataSource;
        this.properties = properties;
    }

    /**
     * Runs the module's Flyway migrations into the configured schema, then creates the name-holder indexes that do not
     * exist yet. Safe to repeat: applied migrations and existing indexes are skipped.
     *
     * @throws IllegalArgumentException if the schema, a name-holder index name or yaci's current schema is not a safe
     *                                  identifier
     */
    public void install() {
        String schema = requireSafe(properties.getSchema(), "store.dbsync-compat.schema");
        for (String name : properties.getNameHolderIndexes()) {
            requireSafe(name, "store.dbsync-compat.name-holder-indexes");
        }

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String yaciSchema = requireSafe(jdbc.queryForObject("SELECT current_schema()", String.class),
                "the datasource's current schema");

        MigrateResult migrated = Flyway.configure()
                .dataSource(dataSource)
                .locations(LOCATION)
                .schemas(schema)
                .defaultSchema(schema)
                .table(HISTORY_TABLE)
                .placeholders(Map.of("schema", schema, "yaci", yaciSchema))
                .load()
                .migrate();
        if (migrated.migrations.stream().anyMatch(m -> "1".equals(m.version))) {
            // V1 deletes any worker checkpoint left from an earlier install in its own transaction
            log.info("dbsync-compat schema '{}' created: the worker starts from block 1", schema);
        }

        for (String name : properties.getNameHolderIndexes()) {
            jdbc.execute("CREATE INDEX IF NOT EXISTS " + name + " ON " + schema + ".index_name_holder (x)");
        }
        log.info("dbsync-compat schema '{}' installed over yaci schema '{}', {} name-holder indexes",
                schema, yaciSchema, properties.getNameHolderIndexes().size());
    }

    /**
     * Checks an identifier that goes into DDL or SQL text, where it cannot be bound as a parameter.
     *
     * @param identifier the name to check
     * @param what       what the name is, for the error message
     * @return {@code identifier}, unchanged
     * @throws IllegalArgumentException if it is null or is not lower-case letters, digits and underscores (not starting
     *                                  with a digit, at most 63 characters)
     */
    public static String requireSafe(String identifier, String what) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Unsafe identifier '" + identifier + "' for " + what
                    + ": it must match " + SAFE_IDENTIFIER.pattern());
        }
        return identifier;
    }
}
