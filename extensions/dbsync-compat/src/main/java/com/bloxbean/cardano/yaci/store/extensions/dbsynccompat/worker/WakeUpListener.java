package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.events.RollbackEvent;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Wakes the worker once yaci has committed a block or a rollback. It runs on yaci's thread, so it only signals: no
 * database work, and nothing it does can throw into yaci. Heard after commit, so the worker reads what yaci wrote;
 * without a transaction (fallbackExecution) it is heard at once.
 */
@Slf4j
public class WakeUpListener {

    private final CompatWorker worker;

    /**
     * Creates a listener that wakes a worker.
     *
     * @param worker the worker to wake
     */
    public WakeUpListener(CompatWorker worker) {
        this.worker = worker;
    }

    /**
     * Wakes the worker after yaci committed a block.
     *
     * @param event the commit event; not read
     */
    @SuppressWarnings("rawtypes")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCommit(CommitEvent event) {
        signal();
    }

    /**
     * Wakes the worker after yaci committed a rollback.
     *
     * @param event the rollback event; not read
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRollback(RollbackEvent event) {
        signal();
    }

    private void signal() {
        try {
            worker.wakeUp();
        } catch (Throwable t) {
            log.debug("dbsync-compat: wake-up failed: {}", t.toString());
        }
    }
}
