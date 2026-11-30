package com.bloxbean.cardano.yaci.store.admin.cli.snapshot;

import com.bloxbean.cardano.yaci.store.snapshot.spec.SnapshotSpecRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class NotRestoredTest {
    private final SnapshotSpecRegistry registry = SnapshotSpecRegistry.builtIn();

    @Test
    void groupsWhatASnapshotDoesNotRestoreByWhy() {
        var addressTxAmount = registry.byId("address-tx-amount").orElseThrow();
        List<String> limitations = List.of(
                "address: 3 of its exported files predate the export column 'stake_credential'",
                "address_tx_amount: " + addressTxAmount.reason());

        var groups = NotRestored.of(limitations, registry.all(), 7, List.of());

        assertThat(groups.differs()).containsExactly(limitations.get(0));
        assertThat(groups.optional()).containsExactly(limitations.get(1));
        assertThat(groups.notNeeded()).singleElement().asString().startsWith("ptr_address: ");
    }

    @Test
    void aTargetIsToldAboutOptionalTablesItTurnsOnThatNoSnapshotCarries() {
        var addressBalance = registry.byId("address-balance").orElseThrow();

        var groups = NotRestored.of(List.of(), registry.all(), 7, List.of(addressBalance));

        assertThat(groups.differs()).isEmpty();
        assertThat(groups.optional()).singleElement().asString()
                .startsWith("address_balance: ").contains("wrong balances");
    }

    @Test
    void ptrAddressIsALimitationForAPointBeforeConway() {
        String beforeConway = "ptr_address: not restored, and the snapshot point (era 6) is before the era from"
                + " which a restored store no longer needs it";

        var groups = NotRestored.of(List.of(beforeConway), registry.all(), 6, List.of());

        assertThat(groups.differs()).containsExactly(beforeConway);
        assertThat(groups.notNeeded()).isEmpty();
    }
}
