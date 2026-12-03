package com.bloxbean.cardano.yaci.store.common.aot;

import com.bloxbean.cardano.yaci.core.model.governance.actions.UpdateCommittee;
import com.bloxbean.cardano.yaci.core.model.jackson.UnsignedLongJsonSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.core.io.support.SpringFactoriesLoader;

import static org.assertj.core.api.Assertions.assertThat;

class JacksonRuntimeHintsTest {

    @Test
    void registersYacisSerializersAndGovernanceModel() throws Exception {
        RuntimeHints hints = new RuntimeHints();
        new JacksonRuntimeHints().registerHints(hints, getClass().getClassLoader());

        var reflection = RuntimeHintsPredicates.reflection();
        // The serializer the native sync failed on at the first committee update
        assertThat(reflection.onConstructorInvocation(UnsignedLongJsonSerializer.class.getDeclaredConstructor()))
                .accepts(hints);
        assertThat(reflection.onType(UpdateCommittee.class)).accepts(hints);
        assertThat(JacksonRuntimeHints.governanceModel(getClass().getClassLoader()))
                .contains("com.bloxbean.cardano.yaci.core.model.governance.actions.ParameterChangeAction",
                        "com.bloxbean.cardano.yaci.core.model.governance.actions.TreasuryWithdrawalsAction",
                        "com.bloxbean.cardano.yaci.core.model.governance.actions.NewConstitution");
    }

    @Test
    void isRegisteredForSpringAot() {
        assertThat(SpringFactoriesLoader.forResourceLocation("META-INF/spring/aot.factories")
                .load(RuntimeHintsRegistrar.class))
                .anyMatch(JacksonRuntimeHints.class::isInstance);
    }
}
