package com.bloxbean.cardano.yaci.store.admin.service;

import com.bloxbean.cardano.yaci.store.common.domain.HealthStatus;
import com.bloxbean.cardano.yaci.store.core.service.HealthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AutoRecoveryStartServiceTest {

    @Mock private HealthService healthService;
    @Mock private ApplicationEventPublisher eventPublisher;

    @InjectMocks private AutoRecoveryStartService service;

    @Test
    void noRestartWhenTheSyncWasNotStartedOnPurpose() {
        // store.sync-auto-start=false and no session yet: the instance must not start syncing on its own (#1517)
        when(healthService.getHealthStatus()).thenReturn(HealthStatus.builder().isSyncNotStarted(true).build());

        service.checkHealthAndStart();

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void restartWhenTheConnectionIsLost() {
        when(healthService.getHealthStatus()).thenReturn(HealthStatus.builder().isReceivingBlocks(true).build());

        service.checkHealthAndStart();

        verify(eventPublisher).publishEvent(any(Object.class));
    }
}
