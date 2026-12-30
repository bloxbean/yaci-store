package com.bloxbean.cardano.yaci.store.common.aot;

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

// In the staking store because its pool registration has the JSON columns the native sync first failed on.
class JsonColumnClonerEntityScanTest {

    @Test
    void findsTheEntitiesJsonAttributeTypes() {
        // PoolRegistrationEnity: Set<String> poolOwners, List<Relay> relays
        assertThat(JsonColumnClonerRuntimeHints.jsonAttributeTypes(getClass().getClassLoader()))
                .contains(Set.class, String.class, List.class);
    }

    @Test
    void registersSerializationForTheCollectionsThatHoldThem() {
        RuntimeHints hints = new RuntimeHints();
        new JsonColumnClonerRuntimeHints().registerHints(hints, getClass().getClassLoader());

        assertThat(RuntimeHintsPredicates.serialization().onType(HashSet.class)).accepts(hints);
        assertThat(RuntimeHintsPredicates.serialization().onType(String.class)).accepts(hints);
    }
}
