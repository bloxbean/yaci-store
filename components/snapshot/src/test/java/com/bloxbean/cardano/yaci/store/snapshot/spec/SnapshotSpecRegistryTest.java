package com.bloxbean.cardano.yaci.store.snapshot.spec;

import com.bloxbean.cardano.yaci.store.snapshot.load.SqlResources;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotSpecRegistryTest {

    @Test
    void everyBuiltInSpecificationLoads() {
        SnapshotSpecRegistry registry = SnapshotSpecRegistry.builtIn();
        assertThat(registry.all()).isNotEmpty();
        assertThat(registry.importedTables()).isNotEmpty();
        assertThat(registry.handlerTables())
                .extracting(SnapshotTableSpec::targetTable)
                .contains("cursor_", "era", "adapot_jobs");
    }

    @Test
    void everyTargetTableIsClaimedByExactlyOneSpecification() {
        SnapshotSpecRegistry registry = SnapshotSpecRegistry.builtIn();
        assertThat(registry.all())
                .extracting(SnapshotTableSpec::targetTable)
                .doesNotHaveDuplicates();
    }

    @Test
    void specDigestsAreStableAcrossRegistryInstances() {
        Map<String, String> first = SnapshotSpecRegistry.builtIn().digests();
        Map<String, String> second = SnapshotSpecRegistry.builtIn().digests();
        assertThat(first).isEqualTo(second);
        assertThat(first.values()).allSatisfy(d -> assertThat(d).hasSize(64));
    }

    @Test
    void importedTablesAreOrderedAfterTheirDependencies() {
        List<SnapshotTableSpec> ordered = SnapshotSpecRegistry.builtIn().importedTables();
        for (int i = 0; i < ordered.size(); i++) {
            for (String dep : ordered.get(i).importSpec().dependencies()) {
                int depIndex = -1;
                for (int j = 0; j < ordered.size(); j++) {
                    if (ordered.get(j).id().equals(dep)) {
                        depIndex = j;
                        break;
                    }
                }
                assertThat(depIndex)
                        .as("dependency '%s' of '%s' must load first", dep, ordered.get(i).id())
                        .isBetween(0, i - 1);
            }
        }
    }

    @Test
    void everySqlTransformResourceExistsAndIsReadOnly() {
        for (SnapshotTableSpec spec : SnapshotSpecRegistry.builtIn().importedTables()) {
            if (spec.importSpec().mode() == ImportMode.SQL) {
                assertThat(SqlResources.read(spec.importSpec().selectResource()))
                        .as("transform for %s", spec.id())
                        .isNotBlank();
            }
        }
    }

    @Test
    void poolMarginRationalsAreRestored() {
        // The AdaPot reward calculation reads the exact margin rational, not the float. Leaving these
        // to their column defaults makes a restored database split every pool's rewards at margin
        // zero, which drifts the AdaPot from the chain at the first epoch boundary after a restore.
        SnapshotTableSpec spec = SnapshotSpecRegistry.builtIn().byId("pool-registration").orElseThrow();
        assertThat(spec.importSpec().useTargetDefaults())
                .doesNotContain("margin_numerator", "margin_denominator");
        assertThat(spec.lossy()).doesNotContainKeys("margin_numerator", "margin_denominator");
    }

    @Test
    void everyDeclaredDependencyResolves() {
        SnapshotSpecRegistry registry = SnapshotSpecRegistry.builtIn();
        for (SnapshotTableSpec spec : registry.all()) {
            for (String dep : spec.importSpec().dependencies()) {
                assertThat(registry.byId(dep))
                        .as("dependency '%s' of '%s'", dep, spec.id())
                        .isPresent();
            }
        }
    }

    @Test
    void customSpecificationsRequireExplicitAcknowledgement(@TempDir Path dir) throws IOException {
        Path custom = writeCustom(dir, "my-table", "my_table");
        assertThatThrownBy(() -> SnapshotSpecRegistry.load(List.of(custom), false))
                .isInstanceOf(SpecException.class)
                .hasMessageContaining("--allow-custom-specs");

        SnapshotSpecRegistry registry = SnapshotSpecRegistry.load(List.of(custom), true);
        assertThat(registry.byId("my-table")).isPresent();
        assertThat(registry.isBuiltIn(registry.byId("my-table").orElseThrow())).isFalse();
    }

    @Test
    void aCustomSpecificationCannotOverrideABuiltInOne(@TempDir Path dir) throws IOException {
        SnapshotTableSpec builtIn = SnapshotSpecRegistry.builtIn().byId("block").orElseThrow();
        Path custom = writeCustom(dir, builtIn.id(), "block");
        assertThatThrownBy(() -> SnapshotSpecRegistry.load(List.of(custom), true))
                .isInstanceOf(SpecException.class)
                .hasMessageContaining("cannot override the built-in definition");
    }

    @Test
    void twoSpecificationsCannotClaimTheSameTargetTable(@TempDir Path dir) throws IOException {
        Path custom = writeCustom(dir, "my-block-copy", "block");
        assertThatThrownBy(() -> SnapshotSpecRegistry.load(List.of(custom), true))
                .isInstanceOf(SpecException.class)
                .hasMessageContaining("is claimed by both");
    }

    @Test
    void circularDependenciesAreRejected() {
        SnapshotTableSpec a = spec("a", "b");
        SnapshotTableSpec b = spec("b", "a");
        assertThatThrownBy(() -> SnapshotSpecRegistry.orderByDependencies(List.of(a, b)))
                .isInstanceOf(SpecException.class)
                .hasMessageContaining("Circular snapshot dependency");
    }

    private static SnapshotTableSpec spec(String id, String dependsOn) {
        return new SnapshotTableSpec(id, 1, "m", TableKind.CHAIN_DATA, RestoreMode.IMPORT, null,
                null, null,
                new SnapshotTableSpec.Import(id, ImportMode.DIRECT, Map.of(), List.of(), List.of(),
                        null, 1, List.of(dependsOn), BatchBoundary.FILE_SET, 0, null, null),
                new SnapshotTableSpec.Validation(List.of("k"), List.of(), List.of(), List.of()),
                Map.of(), null, "digest", "test");
    }

    private static Path writeCustom(Path dir, String id, String targetTable) throws IOException {
        Path file = dir.resolve(id + ".yml");
        Files.writeString(file, """
                snapshot-table:
                  id: %s
                  spec-version: 1
                  module: custom
                  kind: CHAIN_DATA
                  restore: IMPORT
                  source:
                    exporter-id: %s
                    ducklake-relation: %s
                    partition:
                      strategy: DAILY
                      column: block_time
                  consistency:
                    cutoff:
                      type: SLOT_LTE
                      column: slot
                  import:
                    target-table: %s
                    mode: DIRECT
                  validation:
                    key: [id]
                """.formatted(id, targetTable, targetTable, targetTable));
        return file;
    }

    @Test
    void exportLeavesOutOnlyTheImportedTablesOfDisabledModules() {
        SnapshotSpecRegistry all = SnapshotSpecRegistry.builtIn();
        SnapshotSpecRegistry export = all.withoutImportedTablesOf(java.util.Set.of("assets-ext"));

        assertThat(export.isSelected("cip68-metadata")).isFalse();
        assertThat(export.isSelected("cip113-registry-node")).isFalse();
        assertThat(all.isSelected("cip113-registry-node")).isTrue();
        assertThat(all.byId("cip113-registry-node").orElseThrow().optional()).isFalse();
        assertThat(all.byId("cip113-registry-node").orElseThrow().mustMatch()).containsExactly(
                "store.assets.ext.cip113.enabled", "store.assets.ext.cip113.registry-nft-policy-ids");
        assertThat(export.importedTables()).noneMatch(s -> s.module().equals("assets-ext"));
        // registry-sourced extension tables stay classified, so the manifest still lists them
        assertThat(export.isSelected("cip26-metadata")).isTrue();
        assertThat(export.isSelected("block")).isTrue();

        assertThat(all.withoutImportedTablesOf(java.util.Set.of("no-such-module"))).isSameAs(all);
    }

    @Test
    void optionalCborTablesFollowTheirOwnSettingsIndependently() {
        SnapshotSpecRegistry all = SnapshotSpecRegistry.builtIn();
        assertThat(all.byId("transaction-cbor").orElseThrow().enabledBy())
                .containsExactly("store.transaction.save-cbor", "store.transaction.save-full-tx-cbor");
        assertThat(all.byId("transaction-cbor").orElseThrow().mustMatch()).containsExactly("store.transaction.save-full-tx-cbor");

        SnapshotSpecRegistry none = all.withoutDisabledOptionalTables(p -> false);
        assertThat(none.isSelected("transaction-cbor")).isFalse();
        assertThat(none.isSelected("block-cbor")).isFalse();
        assertThat(none.isSelected("transaction")).isTrue();
        assertThat(none.knownTables()).anyMatch(s -> s.id().equals("transaction-cbor"));

        SnapshotSpecRegistry fullTx = all.withoutDisabledOptionalTables(p -> p.equals("store.transaction.save-full-tx-cbor"));
        assertThat(fullTx.isSelected("transaction-cbor")).isTrue();
        assertThat(fullTx.isSelected("block-cbor")).isFalse();
        SnapshotSpecRegistry blocks = all.withoutDisabledOptionalTables(p -> p.equals("store.blocks.save-cbor"));
        assertThat(blocks.isSelected("block-cbor")).isTrue();
        assertThat(blocks.isSelected("transaction-cbor")).isFalse();

        assertThat(all.withoutDisabledOptionalTables(p -> true)).isSameAs(all);
    }

    /** A target without store.utxo.save-address skips a snapshot's address table; one with it loads it. */
    @Test
    void theAddressTableFollowsSaveAddress() {
        SnapshotSpecRegistry all = SnapshotSpecRegistry.builtIn();
        assertThat(all.byId("address").orElseThrow().enabledBy()).containsExactly("store.utxo.save-address");
        assertThat(all.byId("address").orElseThrow().mustMatch()).isEmpty();

        SnapshotSpecRegistry notSaving = all.withoutDisabledOptionalTables(p -> false);
        assertThat(notSaving.isSelected("address")).isFalse();
        assertThat(notSaving.importedTables()).noneMatch(s -> s.id().equals("address"));
        assertThat(notSaving.isSelected("address-utxo")).isTrue();
        assertThat(notSaving.knownTables()).anyMatch(s -> s.id().equals("address"));

        SnapshotSpecRegistry saving = all.withoutDisabledOptionalTables("store.utxo.save-address"::equals);
        assertThat(saving.isSelected("address")).isTrue();
        assertThat(saving.isSelected("transaction-cbor")).isFalse();
    }

    @Test
    void anEnabledByEntryJoinedWithAmpersandNeedsAllItsSettings() {
        var addressBalance = SnapshotSpecRegistry.builtIn().byId("address-balance").orElseThrow();
        java.util.Map<String, Boolean> on = new java.util.HashMap<>();
        on.put("store.account.address-balance-enabled", true);
        assertThat(addressBalance.enabledIn(p -> on.getOrDefault(p, false))).isFalse();
        on.put("store.account.balance-aggregation-enabled", true);
        assertThat(addressBalance.enabledIn(p -> on.getOrDefault(p, false))).isTrue();
        assertThat(addressBalance.enabledByText())
                .isEqualTo("store.account.balance-aggregation-enabled=true and store.account.address-balance-enabled=true");
    }

    @Test
    void optionalTablesNoSnapshotCarriesAreNotGaps() {
        var registry = SnapshotSpecRegistry.builtIn();
        assertThat(registry.isOptionalNotCarried("address_tx_amount: optional account table")).isTrue();
        assertThat(registry.isOptionalNotCarried("epoch_nonce: the epoch nonce aggregate has no analytics export")).isFalse();
        assertThat(registry.isOptionalNotCarried("address: 3 of its exported files predate the export column")).isFalse();
    }

    @Test
    void ptrAddressIsNeededOnlyBeforeConway() {
        var ptr = SnapshotSpecRegistry.builtIn().byId("ptr-address").orElseThrow();
        assertThat(ptr.restore()).isEqualTo(RestoreMode.NOT_NEEDED);
        assertThat(ptr.neededAt(6)).isTrue();   // Babbage: the Conway transition still reads it
        assertThat(ptr.neededAt(7)).isFalse();  // Conway
    }

    @Test
    void onlyAddressBalanceNeedsItsHistory() {
        assertThat(SnapshotSpecRegistry.builtIn().all().stream().filter(SnapshotTableSpec::needsHistory)
                .map(SnapshotTableSpec::id)).containsExactly("address-balance");
    }
}
