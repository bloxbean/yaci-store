package com.bloxbean.cardano.yaci.store.snapshot.load;

import com.bloxbean.cardano.yaci.store.snapshot.manifest.ManifestValidator;
import com.bloxbean.cardano.yaci.store.snapshot.manifest.Retention;
import com.bloxbean.cardano.yaci.store.snapshot.manifest.SnapshotManifest;
import com.bloxbean.cardano.yaci.store.snapshot.manifest.SourcePruning;
import com.bloxbean.cardano.yaci.store.snapshot.spec.SnapshotSpecRegistry;
import com.bloxbean.cardano.yaci.store.snapshot.spec.SnapshotTableSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What stops a snapshot going to a target because of the settings the two ran with, rather than its
 * tables or schema. The import applies {@link #blockers}; {@code snapshot list --check}, and
 * {@code snapshot download} and {@code snapshot import} with {@code --snapshot latest}, apply
 * {@link #candidateBlockers} before they pick a snapshot, so {@code latest} skips one the import would
 * refuse and takes an older one that fits.
 */
public final class ImportSettingsCheck {

    private ImportSettingsCheck() {
    }

    /**
     * What the import's preflight would refuse a published snapshot for, before anything is downloaded,
     * checked in the same order: the retention the import applies, the specifications, then the settings.
     * The signature, the target's schema and its import journal are checked elsewhere.
     *
     * @param published          the manifest as published
     * @param registry           the specifications selected for the target
     * @param targetSettings     the target's store settings, as for {@link #blockers}
     * @param requestedRetention what the import is asked to drop, e.g. {@code Retention.epochStake(n)}
     * @return the problems, empty when the import would get past them
     */
    public static List<String> candidateBlockers(SnapshotManifest published, SnapshotSpecRegistry registry,
                                                 Map<String, String> targetSettings,
                                                 Map<String, String> requestedRetention) {
        ManifestValidator validator = new ManifestValidator(registry);
        if (published.tables() == null) {
            return validator.validate(published);
        }
        SnapshotManifest manifest;
        try {
            manifest = Retention.apply(published,
                    Retention.forTarget(published, targetSettings, requestedRetention, new TreeMap<>()));
        } catch (IllegalArgumentException e) {
            return List.of(e.getMessage());
        }
        List<String> problems = validator.validate(manifest);
        return problems.isEmpty() ? blockers(manifest, registry, targetSettings) : problems;
    }

    /**
     * @param manifest       the snapshot, with the retention the import applies (see {@link #candidateBlockers})
     * @param registry       the specifications selected for the target
     * @param targetSettings the target's store settings, as {@code SnapshotCliSupport.targetSettings()} builds them:
     *                       every must-match and pruning setting, and the settings that turn on a table
     *                       that needs its history, with its default filled in, since a missing one reads
     *                       as {@code false}
     * @return the problems, empty when the settings allow the import
     */
    public static List<String> blockers(SnapshotManifest manifest, SnapshotSpecRegistry registry,
                                        Map<String, String> targetSettings) {
        List<String> problems = new ArrayList<>(retentionBlockers(manifest, registry, targetSettings));
        problems.addAll(matchingSettingBlockers(manifest, registry, targetSettings));
        problems.addAll(historyBlockers(registry, targetSettings));
        List<String> sourcePruning = SourcePruning.enabled(manifest.pruningSettings());
        if (!sourcePruning.isEmpty()) {
            problems.add(SourcePruning.importBlocker(sourcePruning));
        }
        return problems;
    }

    /**
     * An optional table whose rows build on its earlier rows ({@link SnapshotTableSpec#needsHistory()}) cannot
     * start at the snapshot point: no snapshot carries it, so a target that turns it on would compute wrong
     * values from the first block it syncs. Checked for the tables the registry selects, against the target's
     * settings, which must hold the table's {@link SnapshotTableSpec#enabledBy} settings.
     */
    static List<String> historyBlockers(SnapshotSpecRegistry registry, Map<String, String> targetSettings) {
        List<String> problems = new ArrayList<>();
        for (SnapshotTableSpec spec : registry.all()) {
            if (spec.needsHistory() && spec.enabledIn(p -> "true".equalsIgnoreCase(targetSettings.get(p)))) {
                problems.add(String.format("The target turns on %s (%s), which no snapshot carries. Each row builds"
                        + " on the earlier ones, so a restored store would write wrong values from the snapshot point"
                        + " on. Turn it off on the target, or sync from genesis.", spec.targetTable(),
                        spec.enabledByText()));
            }
        }
        return problems;
    }

    /**
     * A snapshot that keeps only part of a table's history can only go to a target that prunes that
     * table the same way; otherwise the target would present partial history as complete.
     */
    static List<String> retentionBlockers(SnapshotManifest manifest, SnapshotSpecRegistry registry,
                                          Map<String, String> targetSettings) {
        List<String> problems = new ArrayList<>();
        new TreeMap<>(manifest.retentionOrEmpty()).forEach((key, value) -> {
            String table = Retention.table(key);
            boolean selected = registry.byTarget(table).filter(s -> registry.isSelected(s.id())).isPresent();
            String setting = Retention.requiredSetting(key);
            if (!selected || setting == null) {
                return;
            }
            if (!"true".equalsIgnoreCase(targetSettings.getOrDefault(setting, "false"))) {
                problems.add(String.format("This import keeps only part of %s (%s=%s). The target must run with "
                        + "%s=true, or it would present partial history as complete.", table, key, value, setting));
            }
        });
        return problems;
    }

    /**
     * A table holds what the source's settings made it hold, e.g. whole transactions or only their bodies
     * in {@code transaction_cbor}, or the nodes of the CIP-113 registries the source followed; a target
     * that expects something else is refused. An empty optional table holds nothing either way; an empty
     * table that is always written is still checked, since its emptiness came from the source's settings.
     */
    static List<String> matchingSettingBlockers(SnapshotManifest manifest, SnapshotSpecRegistry registry,
                                                Map<String, String> targetSettings) {
        List<String> problems = new ArrayList<>();
        Map<String, String> source = manifest.pruningSettings() == null ? Map.of() : manifest.pruningSettings();
        for (SnapshotTableSpec spec : registry.importedTables()) {
            SnapshotManifest.TableManifest t = manifest.table(spec.id());
            if (t == null || (spec.optional() && t.rowCount() == 0)) {
                continue;
            }
            for (String setting : spec.mustMatch()) {
                // A setting recorded as null reads like one not recorded at all.
                String exported = java.util.Objects.requireNonNullElse(source.get(setting), "false");
                String wanted = java.util.Objects.requireNonNullElse(targetSettings.get(setting), "false");
                if (!exported.equalsIgnoreCase(wanted)) {
                    problems.add(String.format("%s was exported with %s=%s, but the target runs with %s=%s. Use the"
                            + " same setting%s.", spec.targetTable(), setting, exported, setting, wanted,
                            spec.optional() ? ", or turn " + spec.targetTable() + " off on the target"
                                    : ", or import a snapshot exported with it"));
                }
            }
        }
        return problems;
    }
}
