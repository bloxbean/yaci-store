package com.bloxbean.cardano.yaci.store.admin.cli.snapshot;

import com.bloxbean.cardano.yaci.store.snapshot.spec.RestoreMode;
import com.bloxbean.cardano.yaci.store.snapshot.spec.SnapshotTableSpec;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.bloxbean.cardano.yaci.store.admin.cli.common.ConsoleWriter.info;
import static com.bloxbean.cardano.yaci.store.admin.cli.common.ConsoleWriter.warn;
import static com.bloxbean.cardano.yaci.store.admin.cli.common.ConsoleWriter.writeLn;

/**
 * What a snapshot does not restore, grouped by why, so an operator can tell a real difference from the source
 * from a table that is optional or no longer needed.
 *
 * @param differs    what the restored database lacks that the source has: lossy columns, tables without an export
 * @param optional   optional tables no snapshot carries; a store has them in full only from a sync from genesis
 * @param notNeeded  tables a store restored at this point never uses
 */
record NotRestored(List<String> differs, List<String> optional, List<String> notNeeded) {

    /**
     * @param limitations the declared limitations that apply (a manifest's, selected for this target)
     * @param specs       the specifications to classify them with, and to find the tables that are not needed
     * @param era         the snapshot point's era, or null when unknown
     * @param targetOn    optional tables the target turns on, which it gets from no snapshot; empty on export
     */
    static NotRestored of(List<String> limitations, Collection<SnapshotTableSpec> specs, Integer era,
                          Collection<SnapshotTableSpec> targetOn) {
        Set<String> differs = new LinkedHashSet<>();
        Set<String> optional = new LinkedHashSet<>();
        Set<String> listedTables = new LinkedHashSet<>();
        for (String limitation : limitations) {
            String table = tableOf(limitation);
            listedTables.add(table);
            boolean optionalTable = spec(specs, table)
                    .filter(s -> s.optional() && s.restore() == RestoreMode.NOT_RESTORED)
                    .isPresent() && limitation.startsWith(table + ":");
            (optionalTable ? optional : differs).add(limitation);
        }
        for (SnapshotTableSpec s : targetOn) {
            if (s.optional() && s.restore() == RestoreMode.NOT_RESTORED && listedTables.add(s.targetTable())) {
                optional.add(s.targetTable() + ": " + s.reason());
            }
        }
        List<String> notNeeded = new ArrayList<>();
        for (SnapshotTableSpec s : specs) {
            if (s.restore() == RestoreMode.NOT_NEEDED && !listedTables.contains(s.targetTable())
                    && (era == null || !s.neededAt(era))) {
                notNeeded.add(s.targetTable() + ": " + s.reason());
            }
        }
        return new NotRestored(List.copyOf(differs), List.copyOf(optional), List.copyOf(notNeeded));
    }

    void print() {
        if (!differs.isEmpty()) {
            writeLn(warn("Not restored, so the restored database differs from the source (%d):", differs.size()));
            differs.forEach(l -> writeLn("    - %s", l));
        }
        if (!optional.isEmpty()) {
            writeLn(warn("Optional tables that snapshots do not carry (%d):", optional.size()));
            optional.forEach(l -> writeLn("    - %s", l));
        }
        if (!notNeeded.isEmpty()) {
            writeLn(info("Not restored, and not needed after the snapshot point (%d):", notNeeded.size()));
            notNeeded.forEach(l -> writeLn("    - %s", l));
        }
    }

    private static String tableOf(String limitation) {
        int colon = limitation.indexOf(':');
        String head = colon < 0 ? limitation : limitation.substring(0, colon);
        int dot = head.indexOf('.');
        return (dot < 0 ? head : head.substring(0, dot)).trim();
    }

    private static Optional<SnapshotTableSpec> spec(Collection<SnapshotTableSpec> specs, String table) {
        return specs.stream().filter(s -> table.equals(s.targetTable())).findFirst();
    }
}
