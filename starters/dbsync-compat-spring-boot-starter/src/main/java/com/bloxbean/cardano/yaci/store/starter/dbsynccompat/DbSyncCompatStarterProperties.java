package com.bloxbean.cardano.yaci.store.starter.dbsynccompat;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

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

    @Getter
    @Setter
    public static final class Watch {
        private List<String> addresses = new ArrayList<>();
        private List<String> policies = new ArrayList<>();
    }

    @Getter
    @Setter
    public static final class Worker {
        private int batchBlocks = 500;
        private Duration retryBackoff = Duration.ofSeconds(30);
    }

    @Getter
    @Setter
    public static final class Lag {
        /** Null means half the security parameter. */
        private Integer alertBlocks;
    }
}
