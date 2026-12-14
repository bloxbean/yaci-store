package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** yaci's owner_addr index, looked up in the datasource's current schema and cached between checks. */
@Testcontainers(disabledWithoutDocker = true)
class OwnerAddrIndexCheckPostgresIT {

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
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
    }

    private OwnerAddrIndexCheck check() {
        return new OwnerAddrIndexCheck(yaciDs, Duration.ofMinutes(10), Duration.ofMinutes(1), nanos::get);
    }

    @Test
    void missingUntilCreatedAndNoticedAtTheNextRecheck() {
        OwnerAddrIndexCheck check = check();
        assertThat(check.state()).isEqualTo(OwnerAddrIndexCheck.IndexState.MISSING);

        admin.execute("create index idx_address_utxo_owner_addr on " + YACI_SCHEMA + ".address_utxo (owner_addr)");
        // cached: not looked up again on every health call
        assertThat(check.state()).isEqualTo(OwnerAddrIndexCheck.IndexState.MISSING);

        nanos.addAndGet(Duration.ofSeconds(61).toNanos());
        assertThat(check.state()).isEqualTo(OwnerAddrIndexCheck.IndexState.PRESENT);

        admin.execute("drop index " + YACI_SCHEMA + ".idx_address_utxo_owner_addr");
        nanos.addAndGet(Duration.ofMinutes(5).toNanos());
        assertThat(check.state()).isEqualTo(OwnerAddrIndexCheck.IndexState.PRESENT); // present is re-checked less often
        nanos.addAndGet(Duration.ofMinutes(6).toNanos());
        assertThat(check.state()).isEqualTo(OwnerAddrIndexCheck.IndexState.MISSING);
    }

    @Test
    void anIndexOfThatNameInAnotherSchemaDoesNotCount() {
        admin.execute("create schema other");
        admin.execute("create table other.address_utxo (owner_addr varchar(500))");
        admin.execute("create index idx_address_utxo_owner_addr on other.address_utxo (owner_addr)");

        assertThat(check().state()).isEqualTo(OwnerAddrIndexCheck.IndexState.MISSING);
    }

    @Test
    void anUnreachableDatabaseIsUnknownNotAnException() {
        OwnerAddrIndexCheck check = new OwnerAddrIndexCheck(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none"),
                Duration.ofMinutes(10), Duration.ofMinutes(1), nanos::get);

        assertThat(check.state()).isEqualTo(OwnerAddrIndexCheck.IndexState.UNKNOWN);
    }
}
