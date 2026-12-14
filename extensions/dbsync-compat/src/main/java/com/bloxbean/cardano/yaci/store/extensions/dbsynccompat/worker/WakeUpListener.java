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

    public WakeUpListener(CompatWorker worker) {
        this.worker = worker;
    }

    @SuppressWarnings("rawtypes")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCommit(CommitEvent event) {
        signal();
    }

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
