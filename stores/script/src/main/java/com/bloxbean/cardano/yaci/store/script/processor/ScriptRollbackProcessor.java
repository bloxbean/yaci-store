package com.bloxbean.cardano.yaci.store.script.processor;

import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import com.bloxbean.cardano.yaci.store.events.RollbackEvent;
import com.bloxbean.cardano.yaci.store.script.storage.TxScriptStorage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import static com.bloxbean.cardano.yaci.store.script.ScriptStoreConfiguration.STORE_SCRIPT_ENABLED;

/**
 * Rollbacks transaction_scripts table
 */
@Component
@RequiredArgsConstructor
@Transactional
@EnableIf(STORE_SCRIPT_ENABLED)
@Slf4j
public class ScriptRollbackProcessor {

    private final TxScriptStorage txScriptStorage;

    @EventListener
    @Transactional
    public void handleRollbackEvent(RollbackEvent rollbackEvent) {
        //Keep the rows at the rollback point: on a restart the cursor block is not processed again, so nothing would write them back
        int count = txScriptStorage.deleteBySlotGreaterThan(rollbackEvent.getRollbackTo().getSlot());

        log.info("Rollback -- {} transaction_scripts records", count);
    }
}
