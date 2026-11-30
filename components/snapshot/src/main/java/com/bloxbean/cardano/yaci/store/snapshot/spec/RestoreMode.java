package com.bloxbean.cardano.yaci.store.snapshot.spec;

/**
 * How a target table is restored. Every table created by Flyway must carry exactly one of these,
 * so a new migration cannot leave a table silently unclassified.
 */
public enum RestoreMode {
    /** Loaded from packaged Parquet through the declarative importer. */
    IMPORT,
    /** Rebuilt by a named {@code SnapshotHandler} (control state such as {@code cursor_}). */
    HANDLER,
    /** Proven empty at export time for the supported profile; the importer leaves it empty. */
    EMPTY_EXPECTED,
    /** Repopulated by the application itself after restart (live/local caches). */
    RUNTIME_REBUILT,
    /** Declared limitation: no source data exists. Recorded in the manifest and the import report. */
    NOT_RESTORED,
    /**
     * Not restored because a store restored at a point from {@code not-needed-from-era} on never reads or writes it,
     * such as {@code ptr_address}, which only the Babbage to Conway transition reads. Not a limitation then; for an
     * earlier point it is recorded as one.
     */
    NOT_NEEDED
}
