package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Makes the worker a singleton across processes: a Postgres session advisory lock, held on one dedicated connection
 * for as long as the worker runs. Two yaci instances on one database (a rolling restart, a second replica) would
 * otherwise race on the same checkpoint, and two index builders would drop each other's in-progress indexes.
 *
 * <p>The key is derived from the extension's schema. A database holds one dbsync-compat schema, as the checkpoint is
 * one {@code store_state} row: a worker for a second schema gets its own lock here and then stops at
 * {@link CheckpointStore#claim()}. Postgres releases the lock when the session ends, so a crashed process never leaves it held.
 * Only the worker thread calls this class.
 */
@Slf4j
public class WorkerLock {

    private final DataSource dataSource;
    private final long key;
    private Connection connection;

    /**
     * Creates a lock for one extension schema; nothing is locked until {@link #tryAcquire()}.
     *
     * @param dataSource yaci's data source; the lock takes one connection from it while held
     * @param schema     the extension's schema, from which the lock key is derived
     */
    public WorkerLock(DataSource dataSource, String schema) {
        this.dataSource = dataSource;
        this.key = key(schema);
    }

    /**
     * Tries to take the Postgres session advisory lock, without waiting for it.
     *
     * @return true when this process holds the lock: kept from an earlier call while its connection is alive, or
     * acquired now; false when another session holds it
     * @throws SQLException when no connection can be had; the caller retries
     */
    public boolean tryAcquire() throws SQLException {
        if (connection != null) {
            if (alive(connection)) {
                return true;
            }
            log.warn("dbsync-compat: the worker lock's connection was lost; acquiring the lock again");
            closeQuietly();
        }
        Connection c = dataSource.getConnection();
        boolean acquired = false;
        try {
            c.setAutoCommit(true);
            try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                ps.setLong(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    acquired = rs.next() && rs.getBoolean(1);
                }
            }
        } finally {
            if (acquired) {
                connection = c;
            } else {
                c.close();
            }
        }
        return acquired;
    }

    /**
     * True while this process holds the lock as of the last {@link #tryAcquire()}: false before it, after a refused or
     * failed attempt, and after {@link #release()}.
     *
     * @return whether the lock is held
     */
    public boolean held() {
        return connection != null;
    }

    /** Unlocks and closes the connection; a no-op when not held. Never throws. */
    public void release() {
        if (connection == null) {
            return;
        }
        try (PreparedStatement ps = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            ps.setLong(1, key);
            ps.execute();
        } catch (SQLException | RuntimeException e) {
            log.debug("dbsync-compat: unlock failed, closing the session releases it: {}", e.toString());
        }
        closeQuietly();
    }

    private static boolean alive(Connection c) {
        try {
            return c.isValid(5);
        } catch (SQLException _) {
            return false;
        }
    }

    private void closeQuietly() {
        try {
            connection.close();
        } catch (SQLException | RuntimeException e) {
            log.debug("dbsync-compat: closing the lock connection failed: {}", e.toString());
        } finally {
            connection = null;
        }
    }

    /** A stable 64-bit key: the first 8 bytes of SHA-256 of a fixed prefix and the schema name. */
    static long key(String schema) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("yaci-store dbsync-compat worker:" + schema).getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
