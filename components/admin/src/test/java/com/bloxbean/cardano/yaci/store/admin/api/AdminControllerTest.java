package com.bloxbean.cardano.yaci.store.admin.api;

import com.bloxbean.cardano.yaci.store.account.service.AddressBalanceSnapshotService;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.service.StartService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AdminControllerTest {
    private final StartService startService = mock(StartService.class);
    private final AddressBalanceSnapshotService balanceService = mock(AddressBalanceSnapshotService.class);
    private final StoreProperties storeProperties = mock(StoreProperties.class);
    private final AdminController controller = new AdminController(startService, balanceService, storeProperties);

    @Test
    void startsTheSync() {
        assertThat(controller.startSync()).isEqualTo("Sync started");
        verify(startService).start();
    }

    /**
     * With Spring AOT (a GraalVM native image), @ReadOnly(false) is evaluated at build time, so the controller can
     * exist in read-only mode. None of its actions may start, stop or write anything there.
     */
    @Test
    void refusesEveryActionInReadOnlyMode() {
        when(storeProperties.isReadOnlyMode()).thenReturn(true);

        assertThat(controller.startSync()).isEqualTo(AdminController.READ_ONLY_SKIPPED);
        assertThat(controller.restartSync()).isEqualTo(AdminController.READ_ONLY_SKIPPED);
        assertThat(controller.stopSync()).isEqualTo(AdminController.READ_ONLY_SKIPPED);
        assertThat(controller.calculateAddressBalance(List.of("addr1"))).isEqualTo(AdminController.READ_ONLY_SKIPPED);
        assertThat(controller.calculateStakeAddressBalance(List.of("stake1"))).isEqualTo(AdminController.READ_ONLY_SKIPPED);
        verifyNoInteractions(startService, balanceService);
    }
}
