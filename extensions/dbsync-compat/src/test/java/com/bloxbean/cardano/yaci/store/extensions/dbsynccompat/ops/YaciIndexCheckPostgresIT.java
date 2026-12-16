package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** yaci's create-index.sql indexes, looked up in the datasource's current schema and cached between checks. */
@Testcontainers(disabledWithoutDocker = true)
class YaciIndexCheckPostgresIT {

    private static final String YACI_SCHEMA = "yaci_owner";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate admin;
    private final AtomicLong nanos = new AtomicLong();

    @BeforeEach
    void setUp() {
        admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop schema if exists other cascade");
        admin.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        admin.execute("create schema " + YACI_SCHEMA);
        admin.execute("create table " + YACI_SCHEMA + ".address_utxo (tx_hash varchar(64), output_index int, owner_addr varchar(500))");
        admin.execute("create table " + YACI_SCHEMA + ".transaction (tx_hash varchar(64), block bigint)");
        admin.execute("create table " + YACI_SCHEMA + ".transaction_metadata (tx_hash varchar(64))");
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
    }

    private YaciIndexCheck check() {
        return new YaciIndexCheck(yaciDs, Duration.ofMinutes(10), Duration.ofMinutes(1), nanos::get);
    }

    private void createAll() {
        admin.execute("create index idx_address_utxo_owner_addr on " + YACI_SCHEMA + ".address_utxo (owner_addr)");
        admin.execute("create index idx_transaction_block on " + YACI_SCHEMA + ".transaction (block)");
        admin.execute("create index idx_txn_metadata_tx_hash on " + YACI_SCHEMA + ".transaction_metadata (tx_hash)");
    }

    @Test
    void checksEveryCreateIndexSqlIndexTheExtensionNeeds() {
        assertThat(YaciIndexCheck.INDEXES)
                .containsExactly("idx_address_utxo_owner_addr", "idx_transaction_block", "idx_txn_metadata_tx_hash");
        assertThat(check().read())
                .isEqualTo(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.MISSING, YaciIndexCheck.INDEXES));

        admin.execute("create index idx_address_utxo_owner_addr on " + YACI_SCHEMA + ".address_utxo (owner_addr)");
        assertThat(check().read()).isEqualTo(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.MISSING,
                List.of("idx_transaction_block", "idx_txn_metadata_tx_hash")));

        admin.execute("create index idx_transaction_block on " + YACI_SCHEMA + ".transaction (block)");
        admin.execute("create index idx_txn_metadata_tx_hash on " + YACI_SCHEMA + ".transaction_metadata (tx_hash)");
        assertThat(check().read()).isEqualTo(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.PRESENT, List.of()));
    }

    @Test
    void missingUntilCreatedAndNoticedAtTheNextRecheck() {
        YaciIndexCheck check = check();
        assertThat(check.read().state()).isEqualTo(YaciIndexCheck.IndexState.MISSING);

        createAll();
        // cached: not looked up again on every health call
        assertThat(check.read().state()).isEqualTo(YaciIndexCheck.IndexState.MISSING);

        nanos.addAndGet(Duration.ofSeconds(61).toNanos());
        assertThat(check.read().state()).isEqualTo(YaciIndexCheck.IndexState.PRESENT);

        admin.execute("drop index " + YACI_SCHEMA + ".idx_transaction_block");
        nanos.addAndGet(Duration.ofMinutes(5).toNanos());
        assertThat(check.read().state()).isEqualTo(YaciIndexCheck.IndexState.PRESENT); // present is re-checked less often
        nanos.addAndGet(Duration.ofMinutes(6).toNanos());
        assertThat(check.read()).isEqualTo(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.MISSING,
                List.of("idx_transaction_block")));
    }

    @Test
    void indexesOfThoseNamesInAnotherSchemaDoNotCount() {
        admin.execute("create schema other");
        admin.execute("create table other.address_utxo (owner_addr varchar(500))");
        admin.execute("create index idx_address_utxo_owner_addr on other.address_utxo (owner_addr)");

        assertThat(check().read().missing()).contains("idx_address_utxo_owner_addr");
    }

    @Test
    void anUnreachableDatabaseIsUnknownNotAnException() {
        YaciIndexCheck check = new YaciIndexCheck(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none"),
                Duration.ofMinutes(10), Duration.ofMinutes(1), nanos::get);

        assertThat(check.read()).isEqualTo(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.UNKNOWN, List.of()));
    }
}
