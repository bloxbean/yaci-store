package com.bloxbean.cardano.yaci.store.admin.api;

import com.bloxbean.cardano.yaci.store.account.service.AddressBalanceSnapshotService;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.annotation.ReadOnly;
import com.bloxbean.cardano.yaci.store.core.service.StartService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Sync control and balance recalculation. Left out in read-only mode by {@link ReadOnly}; under Spring AOT (a GraalVM
 * native image) that condition is evaluated at build time, so each action also checks read-only mode.
 */
@RestController("AdminController")
@RequestMapping("${apiPrefix}")
@Slf4j
@ReadOnly(false)
@ConditionalOnExpression("${store.admin.api-enabled:false}")
@Tag(name = "Admin API", description = "Admin API for managing the store")
public class AdminController {
    private final StartService startService;
    private final AddressBalanceSnapshotService addressBalanceSnapshotService;
    private final StoreProperties storeProperties;

    static final String READ_ONLY_SKIPPED = "Read-only mode. Skipped";

    public AdminController(@Autowired(required = true) StartService startService,
                           @Autowired(required = false) AddressBalanceSnapshotService addressBalanceSnapshotService,
                           StoreProperties storeProperties) {
        this.startService = startService;
        this.addressBalanceSnapshotService = addressBalanceSnapshotService;
        this.storeProperties = storeProperties;
    }

    @PostMapping(value = "/admin/calculate-address-balance", consumes = {MediaType.APPLICATION_JSON_VALUE})
    @Operation(description = "Calculate address balance for list of addresses and update database")
    public String calculateAddressBalance(@RequestBody List<String> addresses) {
        if (storeProperties.isReadOnlyMode())
            return READ_ONLY_SKIPPED;

        if (addressBalanceSnapshotService == null)
            return "Address balance snapshot service is not enabled. Skipped";
        else
            return addressBalanceSnapshotService.scheduleBalanceCalculationForAddresses(addresses, false)? "Address balance calculation scheduled" : "Skipped";
    }

    @PostMapping(value = "/admin/calculate-stakeaddress-balance", consumes = {MediaType.APPLICATION_JSON_VALUE})
    @Operation(description = "Calculate balance for list of stake addresses and update database")
    public String calculateStakeAddressBalance(@RequestBody List<String> stakeAddresses) {
        if (storeProperties.isReadOnlyMode())
            return READ_ONLY_SKIPPED;

        if (addressBalanceSnapshotService == null)
            return "Address balance snapshot service is not enabled. Skipped";
        else
            return addressBalanceSnapshotService.scheduleBalanceCalculationForAddresses(stakeAddresses, true)? "Stake Address balance calculation scheduled" : "Skipped";
    }

    @PostMapping("/admin/restart-sync")
    @Operation(description = "Restart Sync")
    @SneakyThrows
    public String restartSync() {
        if (storeProperties.isReadOnlyMode())
            return READ_ONLY_SKIPPED;

        if (startService.isStarted()) {
            startService.stop();
            TimeUnit.SECONDS.sleep(2);
            startService.start();

            return "Sync restarted";
        } else {
            return "Skipped";
        }
    }

    @PostMapping("/admin/stop-sync")
    @Operation(description = "Stop Sync")
    @SneakyThrows
    public String stopSync() {
        if (storeProperties.isReadOnlyMode())
            return READ_ONLY_SKIPPED;

        boolean wasStarted = startService.isStarted();
        // Stop even if it is not running: after a failed restart, this keeps auto-recovery from starting it again
        startService.stop();
        log.info("Sync stopped !!!");

        return wasStarted ? "Sync stopped" : "Sync was not running. It will stay stopped";
    }

    @PostMapping("/admin/start-sync")
    @Operation(description = "Start Sync")
    @SneakyThrows
    public String startSync() {
        if (storeProperties.isReadOnlyMode())
            return READ_ONLY_SKIPPED;

        if (!startService.isStarted()) {
            startService.start();
            log.info("Sync started !!!");

            return "Sync started";
        } else {
            return "Skipped as sync is already running";
        }
    }

}
