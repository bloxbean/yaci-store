package com.bloxbean.cardano.yaci.store.plugin.variables;

import com.bloxbean.cardano.yaci.store.plugin.api.VariableProvider;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VariableProviderFactoryTest {
    private static final Map<String, Object> ALL = Map.of("env", "env-value", "named_jdbc", "jdbc-value", "custom", "custom-value");

    @Test
    void returnsTheVariablesOfAllProviders() {
        var factory = factory(() -> Map.of("named_jdbc", "jdbc-value"));

        assertThat(factory.getVariables()).isEqualTo(ALL);
        assertThat(factory.getVariables()).isSameAs(factory.getVariables());
    }

    @Test
    void aCallerNeverSeesAMapThatAnotherThreadIsStillFilling() throws Exception {
        var filling = new CountDownLatch(1);
        var finishFilling = new CountDownLatch(1);
        var firstCall = new AtomicBoolean(true);
        var factory = factory(() -> {
            if (firstCall.getAndSet(false)) {
                filling.countDown();
                await(finishFilling);
            }
            return Map.of("named_jdbc", "jdbc-value");
        });

        var slowCaller = CompletableFuture.supplyAsync(factory::getVariables);
        try {
            await(filling);

            assertThat(factory.getVariables()).isEqualTo(ALL);
        } finally {
            finishFilling.countDown();
        }
        assertThat(slowCaller.get(10, TimeUnit.SECONDS)).isEqualTo(ALL);
    }

    @Test
    void aProviderThatFailsOnceDoesNotLeaveAPartialMap() {
        var firstCall = new AtomicBoolean(true);
        var factory = factory(() -> {
            if (firstCall.getAndSet(false))
                throw new IllegalStateException("not ready");
            return Map.of("named_jdbc", "jdbc-value");
        });

        assertThatThrownBy(factory::getVariables).hasMessage("not ready");

        assertThat(factory.getVariables()).isEqualTo(ALL);
    }

    private static VariableProviderFactory factory(VariableProvider provider) {
        var factory = new VariableProviderFactory(List.of(() -> Map.of("env", "env-value"), provider));
        factory.setConfiguredVariableProviders(List.of(() -> Map.of("custom", "custom-value")));
        return factory;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS))
                throw new IllegalStateException("timed out");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
