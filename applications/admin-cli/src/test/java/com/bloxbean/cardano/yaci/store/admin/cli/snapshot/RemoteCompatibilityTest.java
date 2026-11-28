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
                        List.of(), s.contractDigest()))
                .toList();
        return new SnapshotManifest(1, "snapshot", "now", "test", "test", "1", "duckdb", "1",
                new ConsistencyPoint("preprod", 1, 2, 20, 2, "hash", "prev", 7, 100, 1),
                null, List.of(), sourceSettings, "schema", "flyway", tables, List.of(), List.of());
    }

    private static List<String> problems(MockEnvironment config, SnapshotManifest manifest) {
        var support = new SnapshotCliSupport(config);
        return SnapshotRemoteCommands.compatibility(support.configuredRegistry(), support.targetSettings())
                .apply(manifest);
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

    /** So that {@code latest} skips a snapshot the import would refuse, and takes an older one that fits. */
    @Test
    void refusesASnapshotWhoseSettingsTheImportWouldRefuse() {
        var wholeTransactions = new MockEnvironment()
                .withProperty("store.transaction.save-cbor", "true")
                .withProperty("store.transaction.save-full-tx-cbor", "true");
        var bodiesOnly = withoutAssetsExt(Map.of("store.transaction.save-cbor", "true",
                "store.transaction.save-full-tx-cbor", "false"), "transaction-cbor");
        var wholeOnes = withoutAssetsExt(Map.of("store.transaction.save-cbor", "true",
                "store.transaction.save-full-tx-cbor", "true"), "transaction-cbor");

        // The fixtures' row counts have no files behind them, which the manifest validator reports on its own.
        String mismatch = "transaction_cbor was exported with store.transaction.save-full-tx-cbor=false";
        assertThat(problems(wholeTransactions, bodiesOnly)).anyMatch(p -> p.contains(mismatch));
        assertThat(problems(wholeTransactions, wholeOnes)).noneMatch(p -> p.contains("was exported with"));
    }

    @Test
    void refusesASnapshotFromAPruningSource() {
        assertThat(problems(new MockEnvironment(), withoutAssetsExt(Map.of("store.utxo.pruning-enabled", "true"))))
                .anyMatch(p -> p.contains("store.utxo.pruning-enabled=true"));
    }
}
