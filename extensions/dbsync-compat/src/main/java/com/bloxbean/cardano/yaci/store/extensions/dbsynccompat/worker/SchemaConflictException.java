package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * Another dbsync-compat schema owns this database's checkpoint. The checkpoint is a single row in yaci's
 * {@code store_state}, so a database holds one dbsync-compat schema; a worker for a second one stops before it installs
 * anything (a first install would reset that row) and never writes to the row.
 */
public class SchemaConflictException extends IllegalStateException {

    /**
     * @param owner  the schema the checkpoint row names
     * @param schema this worker's schema
     */
    public SchemaConflictException(String owner, String schema) {
        super("the dbsync-compat checkpoint in store_state belongs to schema '" + owner + "', not '" + schema
                + "': one dbsync-compat schema per database. Configure schema '" + owner + "', or drop that schema and "
                + "delete store_state row '" + CheckpointStore.STATE_ID + "' to move to '" + schema + "'");
    }
}
