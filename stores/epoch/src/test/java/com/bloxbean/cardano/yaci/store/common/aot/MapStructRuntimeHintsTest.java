package com.bloxbean.cardano.yaci.store.common.aot;

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import static org.assertj.core.api.Assertions.assertThat;

// In the epoch store: it uses common's ProtocolParamUpdateMapper and has a decorated mapper of its own.
class MapStructRuntimeHintsTest {

    @Test
    void registersPlainAndDecoratedMapperImplementations() {
        var implementations = MapStructRuntimeHints.implementations(getClass().getClassLoader());

        // The mapper the native sync first failed on (block 146), from yaci-store-common.
        assertThat(implementations).contains("com.bloxbean.cardano.yaci.store.common.mapper.ProtocolParamUpdateMapperImpl");
        // @DecoratedWith: Mappers.getMapper creates DomainMapperImpl, which delegates to DomainMapperImpl_.
        assertThat(implementations).contains(
                "com.bloxbean.cardano.yaci.store.epoch.mapper.DomainMapperImpl",
                "com.bloxbean.cardano.yaci.store.epoch.mapper.DomainMapperImpl_");
    }

    @Test
    void allowsCreatingThemReflectively() {
        RuntimeHints hints = new RuntimeHints();
        new MapStructRuntimeHints().registerHints(hints, getClass().getClassLoader());

        assertThat(RuntimeHintsPredicates.reflection().onType(
                TypeReference.of("com.bloxbean.cardano.yaci.store.common.mapper.ProtocolParamUpdateMapperImpl")))
                .accepts(hints);
    }
}
