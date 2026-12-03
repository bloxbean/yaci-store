package com.bloxbean.cardano.yaci.store.blocks;

import com.bloxbean.cardano.yaci.store.blocks.jooq.tables.pojos.Block;
import com.bloxbean.cardano.yaci.store.blocks.jooq.tables.records.BlockRecord;
import com.bloxbean.cardano.yaci.store.common.aot.JooqGeneratedClassesRuntimeHints;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import static org.assertj.core.api.Assertions.assertThat;

// In the blocks store because common has no jOOQ-generated classes of its own.
class JooqGeneratedClassesRuntimeHintsTest {

    @Test
    void registersTheStoresGeneratedPojosAndRecords() throws Exception {
        RuntimeHints hints = new RuntimeHints();
        new JooqGeneratedClassesRuntimeHints().registerHints(hints, getClass().getClassLoader());

        var reflection = RuntimeHintsPredicates.reflection();
        for (Class<?> type : new Class<?>[]{Block.class, BlockRecord.class}) {
            assertThat(reflection.onType(type)).as(type.getName()).accepts(hints);
            assertThat(reflection.onConstructorInvocation(type.getDeclaredConstructor())).accepts(hints);
        }
        // What jOOQ's DefaultRecordMapper uses to fill a mutable POJO.
        assertThat(reflection.onMethodInvocation(Block.class.getMethod("setNumber", Long.class))).accepts(hints);
        assertThat(reflection.onFieldAccess(Block.class.getDeclaredField("number"))).accepts(hints);
    }
}
