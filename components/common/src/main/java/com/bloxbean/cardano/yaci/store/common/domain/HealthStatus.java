package com.bloxbean.cardano.yaci.store.common.domain;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class HealthStatus {
    private boolean isConnectionAlive;

    /**
     * This is to indicate if the service is scheduled to stop
     */
    private boolean isScheduleToStop;

    /**
     * The sync is being started and has not connected yet
     */
    private boolean isStarting;

    /**
     * The sync was never started, because store.sync-auto-start is false (e.g. an API-only instance).
     * Not set any more once a sync is started, e.g. through the admin API.
     */
    private boolean isSyncNotStarted;

    /**
     * This is to indicate if there is any error
     */
    private boolean isError;

    private int lastKeepAliveResponseCookie;
    private long lastKeepAliveResponseTime;
    private long lastReceivedBlockTime;

    /**
     * Time since last block was received in milliseconds
     */
    private long timeSinceLastBlock;

    /**
     * Indicates if blocks are being received within the configured threshold
     */
    private boolean isReceivingBlocks;

    /**
     * The configured block receive delay threshold in milliseconds
     */
    private long blockReceiveDelayThreshold;
}
