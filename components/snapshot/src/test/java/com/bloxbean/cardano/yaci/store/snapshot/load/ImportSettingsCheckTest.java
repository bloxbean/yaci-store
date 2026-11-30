package com.bloxbean.cardano.yaci.store.snapshot.load;

import com.bloxbean.cardano.yaci.store.snapshot.manifest.ConsistencyPoint;
import com.bloxbean.cardano.yaci.store.snapshot.manifest.Retention;
import com.bloxbean.cardano.yaci.store.snapshot.manifest.SnapshotManifest;
import com.bloxbean.cardano.yaci.store.snapshot.spec.SnapshotSpecRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ImportSettingsCheckTest {
    private static final String FULL_TX_CBOR = "store.transaction.save-full-tx-cbor";
    private static final String CIP113_REGISTRIES = "store.assets.ext.cip113.registry-nft-policy-ids";

    private static final String AGGREGATION = "store.account.balance-aggregation-enabled";
    private static final String ADDRESS_BALANCE = "store.account.address-balance-enabled";

    private final SnapshotSpecRegistry registry = SnapshotSpecRegistry.builtIn();

    /** Every built-in table; {@code withRows} have one row, the others none. */
    private SnapshotManifest manifest(Map<String, String> sourceSettings, Map<String, String> retention,
                                      String... withRows) {
        var rows = List.of(withRows);
        var tables = registry.all().stream()
                .map(s -> new SnapshotManifest.TableManifest(s.id(), s.specVersion(), s.digest(), s.module(),
                        s.kind().name(), s.restore().name(), s.reason(), s.relation(), null, s.targetTable(), null,
                        null, 1, List.of(), rows.contains(s.id()) ? 1 : 0, List.of(), null, Map.of(), Map.of(),
                        List.of(), s.contractDigest()))
                .toList();
        return new SnapshotManifest(1, "snapshot", "now", "test", "test", "1", "duckdb", "1",
                new ConsistencyPoint("preprod", 1, 2, 20, 2, "hash", "prev", 7, 100, 1),
                null, List.of(), sourceSettings, "schema", "flyway", tables, List.of(), List.of(), Map.of(),
                null, retention);
    }

    @Test
    void refusesATargetThatTurnsOnAddressBalance() {
        var m = manifest(Map.of(), Map.of());
        var on = Map.of(AGGREGATION, "true", ADDRESS_BALANCE, "true");

        assertThat(ImportSettingsCheck.blockers(m, registry, on)).singleElement().asString()
                .contains("turns on address_balance").contains(ADDRESS_BALANCE + "=true")
                .contains("sync from genesis");
        assertThat(ImportSettingsCheck.candidateBlockers(m, registry, on, Map.of())).singleElement()
                .asString().contains("turns on address_balance");
        // Both settings turn it on; either one off is fine.
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of(AGGREGATION, "true", ADDRESS_BALANCE, "false")))
                .isEmpty();
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of(ADDRESS_BALANCE, "true"))).isEmpty();
        // A target without the account store does not select the table at all.
        assertThat(ImportSettingsCheck.blockers(m, registry.selectModules(java.util.Set.of("core", "blocks")), on))
                .isEmpty();
    }

    @Test
    void sameSettingsOnBothSidesAllowTheImport() {
        var m = manifest(Map.of(FULL_TX_CBOR, "true"), Map.of(), "transaction-cbor");
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of(FULL_TX_CBOR, "true"))).isEmpty();
    }

    @Test
    void refusesWholeTransactionsWhereTheTargetExpectsBodiesAndTheReverse() {
        var bodies = manifest(Map.of(FULL_TX_CBOR, "false"), Map.of(), "transaction-cbor");
        assertThat(ImportSettingsCheck.blockers(bodies, registry, Map.of(FULL_TX_CBOR, "true")))
                .singleElement().asString()
                .contains("transaction_cbor was exported with " + FULL_TX_CBOR + "=false")
                .contains("turn transaction_cbor off on the target");

        var whole = manifest(Map.of(FULL_TX_CBOR, "true"), Map.of(), "transaction-cbor");
        assertThat(ImportSettingsCheck.blockers(whole, registry, Map.of())).hasSize(1);
    }

    @Test
    void anEmptyOptionalTableHoldsNothingToMismatch() {
        var m = manifest(Map.of(FULL_TX_CBOR, "false"), Map.of());
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of(FULL_TX_CBOR, "true"))).isEmpty();
    }

    @Test
    void anEmptyTableThatIsAlwaysWrittenIsStillChecked() {
        var m = manifest(Map.of(CIP113_REGISTRIES, "aa"), Map.of());
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of(CIP113_REGISTRIES, "bb")))
                .singleElement().asString()
                .contains("cip113_registry_node was exported with " + CIP113_REGISTRIES + "=aa")
                .contains("import a snapshot exported with it");
    }

    @Test
    void refusesASnapshotFromAPruningSource() {
        var m = manifest(Map.of("store.utxo.pruning-enabled", "true"), Map.of());
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of()))
                .singleElement().asString().contains("store.utxo.pruning-enabled=true");
    }

    @Test
    void partialHistoryNeedsATargetThatPrunesTheTableTheSameWay() {
        var m = manifest(Map.of(), Retention.epochStake(8));
        String setting = Retention.requiredSetting(Retention.EPOCH_STAKE_EPOCHS);

        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of()))
                .singleElement().asString().contains("keeps only part of epoch_stake");
        assertThat(ImportSettingsCheck.blockers(m, registry, Map.of(setting, "true"))).isEmpty();
    }

    @Test
    void aTableTheTargetDoesNotImportIsNotChecked() {
        var m = manifest(Map.of(FULL_TX_CBOR, "false"), Map.of(), "transaction-cbor");
        var withoutCbor = registry.withoutDisabledOptionalTables(p -> false);
        assertThat(ImportSettingsCheck.blockers(m, withoutCbor, Map.of(FULL_TX_CBOR, "true"))).isEmpty();
    }
}
