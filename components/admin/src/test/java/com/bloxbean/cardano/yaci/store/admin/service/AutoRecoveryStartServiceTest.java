package com.bloxbean.cardano.yaci.store.admin.service;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.domain.HealthStatus;
import com.bloxbean.cardano.yaci.store.core.service.HealthService;
import com.bloxbean.cardano.yaci.store.events.internal.RequiredSyncRestartEvent;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AutoRecoveryStartServiceTest {
    private final HealthService healthService = mock(HealthService.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    private final StoreProperties storeProperties = mock(StoreProperties.class);
    private final AutoRecoveryStartService service = new AutoRecoveryStartService(healthService, publisher, storeProperties);

    @Test
    void asksForARestartWhenTheConnectionIsLost() {
        when(healthService.getHealthStatus()).thenReturn(HealthStatus.builder().isConnectionAlive(false).build());

        service.checkHealthAndStart();

        verify(publisher).publishEvent(any(RequiredSyncRestartEvent.class));
    }

    /**
     * With Spring AOT (a GraalVM native image), @ReadOnly(false) is evaluated at build time, so the service can exist
     * in read-only mode, where the connection is never alive. It must not ask for a restart there.
     */
    @Test
    void doesNothingInReadOnlyMode() {
        when(storeProperties.isReadOnlyMode()).thenReturn(true);

        service.checkHealthAndStart();

        verifyNoInteractions(healthService, publisher);
    }
}
