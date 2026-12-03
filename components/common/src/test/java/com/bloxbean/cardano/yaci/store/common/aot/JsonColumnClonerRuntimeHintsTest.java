package com.bloxbean.cardano.yaci.store.common.aot;

import com.bloxbean.cardano.yaci.store.common.config.JsonColumnCloner;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class JsonColumnClonerRuntimeHintsTest {

    @Test
    void includesTheConfigurationAndTheCloner() throws Exception {
        RuntimeHints hints = new RuntimeHints();
        new JsonColumnClonerRuntimeHints().registerHints(hints, getClass().getClassLoader());

        assertThat(RuntimeHintsPredicates.resource().forResource(JsonColumnClonerRuntimeHints.CONFIGURATION))
                .accepts(hints);
        assertThat(RuntimeHintsPredicates.reflection()
                .onConstructorInvocation(JsonColumnCloner.class.getDeclaredConstructor())).accepts(hints);

        // The hint is only useful while the configuration names this cloner.
        var configuration = new Properties();
        try (var in = getClass().getClassLoader().getResourceAsStream(JsonColumnClonerRuntimeHints.CONFIGURATION)) {
            configuration.load(in);
        }
        assertThat(configuration.getProperty("hypersistence.utils.json.serializer"))
                .isEqualTo(JsonColumnCloner.class.getName()).isEqualTo(JsonColumnClonerRuntimeHints.CLONER);
        assertThat(RuntimeHintsPredicates.serialization().onType(java.util.HashSet.class)).accepts(hints);
    }

    @Test
    void isRegisteredForSpringAot() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(JsonColumnClonerRuntimeHints.class::isInstance);
    }
}
