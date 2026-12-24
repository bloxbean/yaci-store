package com.bloxbean.cardano.yaci.store.common.aot;

import org.jooq.types.UShort;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JooqArrayTypeRuntimeHintsTest {

    @Test
    void registersTheArrayClassOfEveryBuiltInDataType() {
        RuntimeHints hints = new RuntimeHints();
        new JooqArrayTypeRuntimeHints().registerHints(hints, getClass().getClassLoader());

        var elementTypes = JooqArrayTypeRuntimeHints.builtInElementTypes();
        // UShort is the first one SQLDataType's initialiser failed on in the native image.
        assertThat(elementTypes).contains(UShort.class, String.class, Long.class, BigDecimal.class,
                OffsetDateTime.class, UUID.class, org.jooq.JSONB.class);
        assertThat(elementTypes).noneMatch(Class::isArray);
        for (Class<?> type : elementTypes) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type.arrayType())).as(type.getName())
                    .accepts(hints);
        }
    }

    @Test
    void isRegisteredForSpringAot() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(JooqArrayTypeRuntimeHints.class::isInstance);
    }
}
