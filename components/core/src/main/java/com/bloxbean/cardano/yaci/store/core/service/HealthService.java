package com.bloxbean.cardano.yaci.store.core.service;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.domain.HealthStatus;
import com.bloxbean.cardano.yaci.store.core.annotation.ReadOnly;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@ReadOnly(false)
@RequiredArgsConstructor
@Slf4j
public class HealthService {
    // How long the Babbage to Conway transition may run before it counts as a stall (about 8 minutes on mainnet)
    private static final long CONWAY_TRANSITION_MAX_MS = 60 * 60 * 1000L;

    private final BlockFetchService blockFetchService;
    private final StoreProperties storeProperties;

    public HealthStatus getHealthStatus() {
        long currentTime = System.currentTimeMillis();
        long lastReceivedBlockTime = blockFetchService.getLastReceivedBlockTime();
        long blockReceiveDelayThreshold = getBlockReceiveDelayThreshold();
        long timeSinceLastReceivedBlock = (lastReceivedBlockTime == 0) ? 0 : (currentTime - lastReceivedBlockTime);

        // A new session gets the full threshold to receive its first block, counted from when it started.
        // Without this, a restart that has not received a block yet is judged by the time of the last block
        // before the outage and is restarted again at the next check.
        long lastActivityTime = Math.max(lastReceivedBlockTime, blockFetchService.getLastSessionStartTime());

        // No block is received while the Conway transition runs. Its end counts as activity too: the last block was
        // received before it started.
        long conwayTransitionStartTime = blockFetchService.getConwayTransitionStartTime();
        boolean isConwayTransitionRunning = conwayTransitionStartTime > 0
                && currentTime - conwayTransitionStartTime <= CONWAY_TRANSITION_MAX_MS;
        lastActivityTime = Math.max(lastActivityTime, blockFetchService.getConwayTransitionEndTime());

        // Consider blocks are being received if:
        // - No session started and no block received yet OR
        // - The Conway transition is running OR
        // - Time since the last block, since the session started, or since that transition ended, is within the threshold
        boolean isReceivingBlocks = (lastActivityTime == 0) || isConwayTransitionRunning
                || (currentTime - lastActivityTime <= blockReceiveDelayThreshold);

        // Read "starting" before the connection: read the other way round, a start that finishes in between
        // would look like a dead connection that is not starting.
        boolean isStarting = blockFetchService.isStarting();
        boolean isConnectionAlive = blockFetchService.isRunning();

        // With store.sync-auto-start=false the sync is not started on purpose. Until it is started (e.g. through
        // the admin API), the missing connection is not a lost connection. A start that failed sets the error flag
        // and is reported as before, so auto-recovery retries it.
        boolean isSyncNotStarted = !storeProperties.isSyncAutoStart()
                && blockFetchService.getLastSessionStartTime() == 0 && lastReceivedBlockTime == 0
                && !blockFetchService.isError();

        return HealthStatus.builder()
                .isConnectionAlive(isConnectionAlive)
                .isScheduleToStop(blockFetchService.isScheduledToStop())
                .isStarting(isStarting)
                .isSyncNotStarted(isSyncNotStarted)
                .isError(blockFetchService.isError())
                .lastKeepAliveResponseCookie(blockFetchService.getLastKeepAliveResponseCookie())
                .lastKeepAliveResponseTime(blockFetchService.getLastKeepAliveResponseTime())
                .lastReceivedBlockTime(lastReceivedBlockTime)
                .timeSinceLastBlock(timeSinceLastReceivedBlock)
                .isReceivingBlocks(isReceivingBlocks)
                .blockReceiveDelayThreshold(blockReceiveDelayThreshold)
                .build();
    }

    private long getBlockReceiveDelayThreshold() {
        // Convert seconds to milliseconds
        return storeProperties.getBlockReceiveDelaySeconds() * 1000L;
    }
}
