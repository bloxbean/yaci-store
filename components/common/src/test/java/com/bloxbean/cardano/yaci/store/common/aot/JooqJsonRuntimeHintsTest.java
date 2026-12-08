package com.bloxbean.cardano.yaci.store.common.aot;

import com.fasterxml.jackson.databind.Module;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.SpringFactoriesLoader;

import static org.assertj.core.api.Assertions.assertThat;

class JooqJsonRuntimeHintsTest {

    @Test
    void coversWhatJooqsJsonConversionLooksUp() throws Exception {
        RuntimeHints hints = new RuntimeHints();
        new JooqJsonRuntimeHints().registerHints(hints, getClass().getClassLoader());

        var reflection = RuntimeHintsPredicates.reflection();
        // org.jooq.impl.Convert._JSON's static initialiser, in this order
        assertThat(reflection.onConstructorInvocation(ObjectMapper.class.getDeclaredConstructor())).accepts(hints);
        assertThat(reflection.onMethodInvocation(ObjectMapper.class.getMethod("registerModule", Module.class)))
                .accepts(hints);
        assertThat(reflection.onMethodInvocation(ObjectMapper.class.getMethod("readValue", String.class, Class.class)))
                .accepts(hints);
        assertThat(reflection.onMethodInvocation(ObjectMapper.class.getMethod("writeValueAsString", Object.class)))
                .accepts(hints);
    }

    @Test
    void isRegisteredForSpringAot() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(JooqJsonRuntimeHints.class::isInstance);
    }
}
