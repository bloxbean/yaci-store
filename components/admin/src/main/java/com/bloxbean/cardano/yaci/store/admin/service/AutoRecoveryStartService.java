package com.bloxbean.cardano.yaci.store.admin.service;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.annotation.ReadOnly;
import com.bloxbean.cardano.yaci.store.core.service.HealthService;
import com.bloxbean.cardano.yaci.store.events.internal.RequiredSyncRestartEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * Asks for a sync restart when the health check fails. Left out in read-only mode by {@link ReadOnly}; under Spring
 * AOT that condition is evaluated at build time, so read-only mode is also checked on each run.
 */
@Service
@ReadOnly(false)
@ConditionalOnProperty(value = "store.admin.auto-recovery-enabled", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
@Slf4j
public class AutoRecoveryStartService {
    private final HealthService healthService;
    private final ApplicationEventPublisher eventPublisher;
    private final StoreProperties storeProperties;

    @Scheduled(fixedRateString = "${store.admin.health-check-interval:120}", initialDelay = 120, timeUnit = TimeUnit.SECONDS)
    public void checkHealthAndStart() {
        if (storeProperties.isReadOnlyMode())
            return;

        var healthStatus = healthService.getHealthStatus();

        // Stopped on purpose, or still starting (a start that fails is retried by the restart processor)
        if (healthStatus.isScheduleToStop() || healthStatus.isStarting())
            return;

        // Check if system is healthy: connection alive, no errors, and receiving blocks
        if (healthStatus.isConnectionAlive() && !healthStatus.isError() && healthStatus.isReceivingBlocks()) {
            if (log.isDebugEnabled())
                log.debug("System healthy: connection alive, no errors, receiving blocks.");
            return;
        }

        if (!healthStatus.isConnectionAlive()) {
            if (log.isDebugEnabled()) {
                log.debug("Connection is not alive, scheduling restart");
            }
        } else if (healthStatus.isError()) {
            if (log.isDebugEnabled()) {
                log.debug("Error detected, scheduling restart");
            }
        } else if (!healthStatus.isReceivingBlocks()) {
            if (log.isDebugEnabled()) {
                log.debug("Not receiving blocks for {} seconds (threshold: {} seconds), scheduling restart",
                        healthStatus.getTimeSinceLastBlock() / 1000,
                        healthStatus.getBlockReceiveDelayThreshold() / 1000);
            }
        }

        // Publish restart event - let RequiredRestartProcessor handle the restart
        RequiredSyncRestartEvent restartEvent = RequiredSyncRestartEvent.builder()
                .reason("HealthCheckFailed")
                .errorCode("HEALTH_CHECK_FAILED")
                .timestamp(System.currentTimeMillis())
                .source("AutoRecoveryStartService")
                .details("Connection not alive or sync error detected")
                .build();

        eventPublisher.publishEvent(restartEvent);
        log.info("Published restart event due to health check failure");
    }

}
