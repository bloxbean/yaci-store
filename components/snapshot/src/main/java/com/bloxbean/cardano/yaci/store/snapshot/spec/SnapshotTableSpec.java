package com.bloxbean.cardano.yaci.store.snapshot.spec;

import java.util.List;
import java.util.Map;

/**
 * Versioned, declarative description of how one table participates in a snapshot.
 *
 * <p>A specification is additive: it describes an <em>already produced</em> analytics relation and
 * the PostgreSQL target it restores into. It never registers, schedules or executes an analytics
 * exporter, and existing exporter configuration (including
 * {@code application-custom-exporters.yml}) is untouched by its presence.
 *
 * <p>Instances are immutable and are loaded from YAML by {@link SnapshotSpecLoader}.
 */
public record SnapshotTableSpec(
        String id,
        int specVersion,
        String module,
        TableKind kind,
        RestoreMode restore,
        /** Mandatory human-readable justification for every non-{@link RestoreMode#IMPORT} table. */
        String reason,
        Source source,
        Consistency consistency,
        Import importSpec,
        Validation validation,
        /** Target column to the reason its value cannot be recovered from the current export. */
        Map<String, String> lossy,
        /**
         * Table-level lossiness that is not attributable to one column -- a source export that is a
         * downsample, for instance. Recorded in the manifest alongside {@link #lossy()}.
         */
        String lossyNote,
        /**
         * SHA-256 of the YAML bytes this spec was loaded from and of its SQL transform resource: the
         * whole spec, import side included. See {@link #contractDigest()} for the export side alone.
         */
        String digest,
        /** Where the spec came from, for diagnostics only. Never written to a manifest. */
        String origin,
        /**
         * Store settings that turn this table on, for a table a store writes only when asked, such as
         * {@code transaction_cbor}. Empty for a table that is always written. An optional table is
         * exported only when the source has one of them set, and imported only when the target does
         * (ADR 0006). Its files go in parts of their own, so a target without it never downloads them.
         */
        List<String> enabledBy,
        /**
         * Store settings whose value must be the same on the source (recorded in the manifest) and the
         * target, because they change what the table holds: {@code store.transaction.save-full-tx-cbor}
         * decides between whole transactions and bodies, the CIP-113 settings which registries'
         * nodes {@code cip113_registry_node} holds. Checked for an optional table only when the
         * snapshot carries rows of it; for any other table always, an empty one included.
         */
        List<String> mustMatch,
        /**
         * For {@link RestoreMode#NOT_NEEDED}: the era value (Conway is 7) from which a restored store no longer needs
         * the table. Null otherwise.
         */
        Integer notNeededFromEra,
        /**
         * For an optional table that is not restored: each row builds on the table's earlier rows, as an
         * address's balance builds on its previous one. A store restored with it turned on would start from
         * nothing and write wrong values, so an import refuses a target that turns it on.
         */
        boolean needsHistory
) {

    public SnapshotTableSpec(String id, int specVersion, String module, TableKind kind, RestoreMode restore,
                             String reason, Source source, Consistency consistency, Import importSpec,
                             Validation validation, Map<String, String> lossy, String lossyNote, String digest,
                             String origin) {
        this(id, specVersion, module, kind, restore, reason, source, consistency, importSpec, validation, lossy,
                lossyNote, digest, origin, List.of(), List.of());
    }

    public SnapshotTableSpec(String id, int specVersion, String module, TableKind kind, RestoreMode restore,
                             String reason, Source source, Consistency consistency, Import importSpec,
                             Validation validation, Map<String, String> lossy, String lossyNote, String digest,
                             String origin, List<String> enabledBy, List<String> mustMatch) {
        this(id, specVersion, module, kind, restore, reason, source, consistency, importSpec, validation, lossy,
                lossyNote, digest, origin, enabledBy, mustMatch, null);
    }

    public SnapshotTableSpec(String id, int specVersion, String module, TableKind kind, RestoreMode restore,
                             String reason, Source source, Consistency consistency, Import importSpec,
                             Validation validation, Map<String, String> lossy, String lossyNote, String digest,
                             String origin, List<String> enabledBy, List<String> mustMatch,
                             Integer notNeededFromEra) {
        this(id, specVersion, module, kind, restore, reason, source, consistency, importSpec, validation, lossy,
                lossyNote, digest, origin, enabledBy, mustMatch, notNeededFromEra, false);
    }

    public SnapshotTableSpec {
        enabledBy = enabledBy == null ? List.of() : List.copyOf(enabledBy);
        mustMatch = mustMatch == null ? List.of() : List.copyOf(mustMatch);
    }

    /** True for a table a store writes only when one of {@link #enabledBy} is set. */
    public boolean optional() {
        return !enabledBy.isEmpty();
    }

    /**
     * Whether {@code settings} (true/false by property name) turn this table on. Always true for a non-optional one.
     * An {@link #enabledBy} entry of settings joined with {@code &} turns it on only when all of them are set.
     */
    public boolean enabledIn(java.util.function.Function<String, Boolean> settings) {
        return !optional() || enabledBy.stream().anyMatch(entry -> java.util.Arrays.stream(entry.split("&"))
                .map(String::trim).allMatch(p -> Boolean.TRUE.equals(settings.apply(p))));
    }

    /** {@link #enabledBy} for a message: {@code a=true or b=true and c=true}. */
    public String enabledByText() {
        return enabledBy.stream().map(entry -> java.util.Arrays.stream(entry.split("&")).map(String::trim)
                        .map(p -> p + "=true").collect(java.util.stream.Collectors.joining(" and ")))
                .collect(java.util.stream.Collectors.joining(" or "));
    }

    /** For {@link RestoreMode#NOT_NEEDED}: whether a point in {@code era} still needs the table, so it is a limitation. */
    public boolean neededAt(int era) {
        return restore == RestoreMode.NOT_NEEDED && notNeededFromEra != null && era < notNeededFromEra;
    }

    /** Stable registry key. */
    public String key() {
        return id + "@" + specVersion;
    }

    public boolean hasSource() {
        return source != null;
    }

    public String targetTable() {
        return importSpec != null ? importSpec.targetTable() : null;
    }

    /** The analytics relation packaged for this spec, or {@code null} when the table has no export. */
    public String relation() {
        return source != null ? source.ducklakeRelation() : null;
    }

    /**
     * Digest of the export contract: what the packaged data is, as opposed to how it is loaded.
     *
     * <p>It covers the identity and classification, the source (exporter, relation, partitioning),
     * the consistency rules, the validation key, bounds and source key, and the declared
     * limitations: everything that decides which files and rows an export contains and what its
     * manifest records. It leaves out the {@code import} section (target mapping, converters, SQL
     * transform, batching, target partitioning) and {@code validation.required-columns}, which only
     * constrain the target. A manifest pins this digest, so an importer with a corrected transform
     * still loads an existing snapshot. Changing anything covered here requires a new
     * {@code spec-version}; a change to how the data is loaded keeps it, and bumps
     * {@code transform-version} when the loaded rows change.
     */
    public String contractDigest() {
        StringBuilder sb = new StringBuilder("snapshot-contract/1\n");
        line(sb, "id", id);
        line(sb, "spec-version", specVersion);
        line(sb, "module", module);
        line(sb, "kind", kind);
        line(sb, "restore", restore);
        line(sb, "reason", reason);
        if (source != null) {
            line(sb, "source.exporter-id", source.exporterId());
            line(sb, "source.ducklake-relation", source.ducklakeRelation());
            line(sb, "source.partition", source.partition().strategy() + "," + source.partition().column()
                    + "," + source.partition().includeByronEpochs());
        }
        if (consistency != null) {
            CompletedEpochRule ce = consistency.completedEpoch();
            line(sb, "consistency.completed-epoch", ce.type() + "," + ce.column() + "," + ce.offset());
            CutoffRule cut = consistency.cutoff();
            line(sb, "consistency.cutoff", cut.type() + "," + cut.column() + "," + cut.offset());
            CoverageRule cov = consistency.coverage();
            line(sb, "consistency.coverage", cov.type() + "," + cov.column());
        }
        if (validation != null) {
            line(sb, "validation.key", String.join(",", validation.key()));
            line(sb, "validation.bounds", String.join(",", validation.bounds()));
            line(sb, "validation.source-key", String.join(",", validation.sourceKey()));
        }
        new java.util.TreeMap<>(lossy == null ? Map.of() : lossy).forEach((c, r) -> line(sb, "lossy." + c, r));
        line(sb, "lossy-note", lossyNote);
        // Only when set, so the contract of every table that is always written stays as it was.
        if (!enabledBy.isEmpty()) {
            line(sb, "enabled-by", String.join(",", enabledBy));
        }
        if (!mustMatch.isEmpty()) {
            line(sb, "must-match", String.join(",", mustMatch));
        }
        if (notNeededFromEra != null) {
            line(sb, "not-needed-from-era", notNeededFromEra);
        }
        return com.bloxbean.cardano.yaci.store.snapshot.util.Digests.sha256Hex(sb.toString());
    }

    private static void line(StringBuilder sb, String key, Object value) {
        String v = value == null ? "~" : value.toString().replace("\\", "\\\\").replace("\n", "\\n");
        sb.append(key).append('=').append(v).append('\n');
    }

    /**
     * Link to the already-registered analytics exporter and the DuckLake relation it produces.
     * Purely descriptive: used for coverage validation and packaging, never for registration.
     */
    public record Source(
            String exporterId,
            String ducklakeRelation,
            Partition partition
    ) {}

    /**
     * @param includeByronEpochs EPOCH partitions start at epoch 0 instead of the first non-Byron epoch,
     *                           for tables that hold rows for Byron epochs
     */
    public record Partition(PartitionStrategy strategy, String column, boolean includeByronEpochs) {
        public Partition(PartitionStrategy strategy, String column) {
            this(strategy, column, false);
        }
    }

    /**
     * How the table constrains, and is constrained by, the snapshot consistency point.
     *
     * @param completedEpoch how far this table gates the newest selectable completed epoch
     * @param cutoff         the predicate that removes rows beyond the selected point
     * @param coverage       a post-selection assertion that the table actually reaches the point
     */
    public record Consistency(
            CompletedEpochRule completedEpoch,
            CutoffRule cutoff,
            CoverageRule coverage
    ) {}

    /**
     * @param offset signed adjustment applied to the observed maximum of {@code column}.
     *               For example {@code block} exports the partial current epoch, so it supports
     *               {@code max(epoch) - 1}; {@code reward} is keyed by earned epoch and supports
     *               completed epoch {@code max(epoch) + 2}.
     */
    public record CompletedEpochRule(CompletedEpochType type, String column, int offset) {
        public static CompletedEpochRule none() {
            return new CompletedEpochRule(CompletedEpochType.NONE, null, 0);
        }
    }

    /**
     * @param offset for {@link CutoffType#EPOCH_LTE_OFFSET}: rows are kept while
     *               {@code column <= completedEpoch - offset}.
     */
    public record CutoffRule(CutoffType type, String column, int offset) {
        public static CutoffRule none() {
            return new CutoffRule(CutoffType.NONE, null, 0);
        }
    }

    public record CoverageRule(CoverageType type, String column) {
        public static CoverageRule none() {
            return new CoverageRule(CoverageType.NONE, null);
        }
    }

    /**
     * The PostgreSQL restore contract.
     *
     * @param columns              explicit target-column mappings; every other target column must be
     *                             matched by identical source name, listed in {@code useTargetDefaults},
     *                             or the spec is rejected
     * @param ignoreSourceColumns  export-only columns (for example the DuckLake partition column)
     * @param useTargetDefaults    target columns intentionally left to their PostgreSQL default
     * @param selectResource       {@link ImportMode#SQL} only: classpath resource holding one read-only SELECT
     * @param dependencies         other spec ids whose files this transform reads
     * @param targetPartitioning   set when the PostgreSQL target is range-partitioned by epoch
     */
    public record Import(
            String targetTable,
            ImportMode mode,
            Map<String, Column> columns,
            List<String> ignoreSourceColumns,
            List<String> useTargetDefaults,
            String selectResource,
            int transformVersion,
            List<String> dependencies,
            BatchBoundary batchBoundary,
            int batchSize,
            TargetPartitioning targetPartitioning,
            String handler
    ) {}

    /**
     * One target column's value source. Exactly one of {@code source}, {@code constant} or
     * {@code useDefault} is set; {@code converter} may accompany {@code source}.
     */
    public record Column(String source, String converter, String constant, boolean useDefault) {}

    /**
     * PostgreSQL range partitioning that the importer must pre-create so rows do not land in the
     * default partition. Naming matches the runtime {@code PostgresPartitionManager}.
     */
    public record TargetPartitioning(String column, String partitionPrefix) {}

    /**
     * @param sourceKey source columns whose distinct-value count equals the number of rows the import
     *                  will produce. Needed only when a transform changes cardinality, as the
     *                  flattened {@code address_utxo} regroup does; otherwise the source row count is
     *                  the target row count.
     */
    public record Validation(List<String> key, List<String> bounds, List<String> requiredColumns,
                             List<String> sourceKey) {}
}
