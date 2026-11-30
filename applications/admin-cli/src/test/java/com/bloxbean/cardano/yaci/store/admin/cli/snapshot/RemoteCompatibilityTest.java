package com.bloxbean.cardano.yaci.store.admin.cli.snapshot;

import com.bloxbean.cardano.yaci.store.snapshot.manifest.ConsistencyPoint;
import com.bloxbean.cardano.yaci.store.snapshot.manifest.SnapshotManifest;
import com.bloxbean.cardano.yaci.store.snapshot.spec.SnapshotSpecRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class RemoteCompatibilityTest {

    /** A snapshot of every built-in table but the assets extension's, exported with {@code sourceSettings}. */
    private static SnapshotManifest withoutAssetsExt(Map<String, String> sourceSettings, String... withRows) {
        var rows = List.of(withRows);
        var tables = SnapshotSpecRegistry.builtIn().all().stream()
                .filter(s -> !s.module().equals("assets-ext"))
                .map(s -> new SnapshotManifest.TableManifest(s.id(), s.specVersion(), s.digest(), s.module(),
                        s.kind().name(), s.restore().name(), s.reason(), s.relation(), null, s.targetTable(), null,
                        null, 1, List.of(), rows.contains(s.id()) ? 1 : 0, List.of(), null, Map.of(), Map.of(),
                        rows.contains(s.id()) ? List.of(new SnapshotManifest.FileEntry("main/" + s.relation()
                                + "/f.parquet", 10, "00", 1, "main/" + s.relation())) : List.of(),
                        s.contractDigest()))
                .toList();
        return new SnapshotManifest(1, "snapshot", "now", "test", "test", "1", "duckdb", "1",
                new ConsistencyPoint("preprod", 1, 2, 20, 2, "hash", "prev", 7, 100, 1),
                null, List.of(), sourceSettings, "schema", "flyway", tables, List.of(), List.of());
    }

    /** What {@code list --check} and {@code --snapshot latest} report for a candidate. */
    private static List<String> problems(MockEnvironment config, SnapshotManifest manifest) {
        var support = new SnapshotCliSupport(config);
        return SnapshotRemoteCommands.importable(support.configuredRegistry(), support.targetSettings(),
                support.defaultRetention()).apply(manifest);
    }

    private static final MockEnvironment WHOLE_TRANSACTIONS = new MockEnvironment()
            .withProperty("store.transaction.save-cbor", "true")
            .withProperty("store.transaction.save-full-tx-cbor", "true");

    private static SnapshotManifest cbor(boolean wholeTransactions) {
        return withoutAssetsExt(Map.of("store.transaction.save-cbor", "true",
                "store.transaction.save-full-tx-cbor", Boolean.toString(wholeTransactions)), "transaction-cbor");
    }

    @Test
    void acceptsASnapshotWithoutTheTablesOfStoresTurnedOffHere() {
        assertThat(problems(new MockEnvironment(), withoutAssetsExt(Map.of()))).isEmpty();
    }

    @Test
    void stillRefusesASnapshotMissingTheTablesOfStoresTurnedOnHere() {
        assertThat(problems(new MockEnvironment().withProperty("store.assets.ext.enabled", "true"),
                withoutAssetsExt(Map.of())))
                .anyMatch(p -> p.contains("Missing manifest specification 'cip68-metadata'"));
    }

    /** address_balance builds on each address's previous balance, so no restored store can turn it on. */
    @Test
    void refusesATargetThatAggregatesAddressBalances() {
        var aggregating = new MockEnvironment().withProperty("store.account.enabled", "true")
                .withProperty("store.account.balance-aggregation-enabled", "true");
        // store.account.address-balance-enabled is on unless turned off
        assertThat(problems(aggregating, withoutAssetsExt(Map.of())))
                .singleElement().asString().contains("turns on address_balance");
        assertThat(problems(aggregating.withProperty("store.account.address-balance-enabled", "false"),
                withoutAssetsExt(Map.of()))).isEmpty();
    }

    /** So that {@code latest} skips a snapshot the import would refuse, and takes an older one that fits. */
    @Test
    void refusesASnapshotWhoseSettingsTheImportWouldRefuse() {
        assertThat(problems(WHOLE_TRANSACTIONS, cbor(false))).containsExactly("transaction_cbor was exported with"
                + " store.transaction.save-full-tx-cbor=false, but the target runs with"
                + " store.transaction.save-full-tx-cbor=true. Use the same setting, or turn transaction_cbor off on"
                + " the target.");
        assertThat(problems(WHOLE_TRANSACTIONS, cbor(true))).isEmpty();
    }

    /** A snapshot named by id is left to the import's own checks, so a mirror can fetch it whatever its settings. */
    @Test
    void aSnapshotNamedByIdIsCheckedOnlyAgainstTheSpecifications() {
        var registry = new SnapshotCliSupport(WHOLE_TRANSACTIONS).configuredRegistry();
        assertThat(SnapshotRemoteCommands.compatibility(registry).apply(cbor(false))).isEmpty();
    }

    @Test
    void refusesWhereTheImportWouldKeepOnlyPartOfAHistoryTheTargetDoesNotPrune() {
        // epoch_stake is the adapot store's, part of the ledger-state profile.
        var support = new SnapshotCliSupport(new MockEnvironment()
                .withProperty("store.account.enabled", "true").withProperty("store.epoch-aggr.enabled", "true")
                .withProperty("store.adapot.enabled", "true").withProperty("store.governance-aggr.enabled", "true"));
        var requested = com.bloxbean.cardano.yaci.store.snapshot.manifest.Retention.epochStake(8);
        assertThat(SnapshotRemoteCommands.importable(support.configuredRegistry(), support.targetSettings(),
                requested).apply(withoutAssetsExt(Map.of())))
                .anyMatch(p -> p.contains("keeps only part of epoch_stake"));
    }

    @Test
    void aMalformedCandidateIsReportedNotThrown() {
        var noTables = new SnapshotManifest(1, "snapshot", "now", "test", "test", "1", "duckdb", "1",
                new ConsistencyPoint("preprod", 1, 2, 20, 2, "hash", "prev", 7, 100, 1),
                null, List.of(), Map.of(), "schema", "flyway", null, List.of(), List.of());
        assertThat(problems(new MockEnvironment(), noTables)).isNotEmpty();

        var nullSetting = new java.util.HashMap<String, String>();
        nullSetting.put("store.transaction.save-cbor", "true");
        nullSetting.put("store.transaction.save-full-tx-cbor", null);
        assertThat(problems(WHOLE_TRANSACTIONS, withoutAssetsExt(nullSetting, "transaction-cbor")))
                .anyMatch(p -> p.contains("save-full-tx-cbor=false"));
    }

    @Test
    void refusesASnapshotFromAPruningSource() {
        assertThat(problems(new MockEnvironment(), withoutAssetsExt(Map.of("store.utxo.pruning-enabled", "true"))))
                .anyMatch(p -> p.contains("store.utxo.pruning-enabled=true"));
    }
}
