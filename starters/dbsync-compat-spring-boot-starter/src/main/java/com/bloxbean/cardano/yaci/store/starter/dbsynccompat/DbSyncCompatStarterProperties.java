package com.bloxbean.cardano.yaci.store.starter.dbsynccompat;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Binding of {@code store.dbsync-compat.*}; copied into the extension's {@code DbSyncCompatProperties}. */
@Getter
@Setter
@ConfigurationProperties(prefix = "store.dbsync-compat", ignoreUnknownFields = true)
public class DbSyncCompatStarterProperties {
    private boolean enabled = false;
    private String schema = "cexplorer";
    private Watch watch = new Watch();
    private List<String> nameHolderIndexes = new ArrayList<>();
    private Worker worker = new Worker();
    private Lag lag = new Lag();

    /** Creates the properties with their defaults. */
    public DbSyncCompatStarterProperties() {
        // nothing to initialise: every field starts at its default
    }

    /** The {@code watch} group: what the worker tracks. */
    @Getter
    @Setter
    public static final class Watch {
        private List<String> addresses = new ArrayList<>();
        private List<String> policies = new ArrayList<>();

        /** Creates the group with empty lists. */
        public Watch() {
            // nothing to initialise: every field starts at its default
        }
    }

    /** The {@code worker} group: batch size, pause between batches while behind, and retry delay. */
    @Getter
    @Setter
    public static final class Worker {
        private int batchBlocks = 500;
        private Duration batchPause = Duration.ZERO;
        private Duration retryBackoff = Duration.ofSeconds(30);

        /** Creates the group with the default batch size (500 blocks), no batch pause and retry delay (30 seconds). */
        public Worker() {
            // nothing to initialise: every field starts at its default
        }
    }

    /** The {@code lag} group: when health turns {@code DEGRADED}. */
    @Getter
    @Setter
    public static final class Lag {
        /** Null means half the security parameter. */
        private Integer alertBlocks;

        /** Creates the group with the threshold unset. */
        public Lag() {
            // nothing to initialise: every field starts at its default
        }
    }
}
