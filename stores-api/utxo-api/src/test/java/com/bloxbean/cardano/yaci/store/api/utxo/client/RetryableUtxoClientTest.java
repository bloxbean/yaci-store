package com.bloxbean.cardano.yaci.store.api.utxo.client;

import com.bloxbean.cardano.yaci.store.client.utxo.UtxoClient;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.UtxoKey;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.resilience.annotation.EnableResilientMethods;
import org.springframework.resilience.annotation.Retryable;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RetryableUtxoClientTest {

    @Configuration
    @EnableResilientMethods
    static class Config {
        static final UtxoClient delegate = mock(UtxoClient.class);

        @Bean
        UtxoClient retryableUtxoClient() {
            return new RetryableUtxoClient(delegate);
        }
    }

    @Test
    void retriesThroughTheSpringProxyUntilTheUtxoIsFound() {
        var key = new UtxoKey("abcd", 0);
        var utxo = AddressUtxo.builder().txHash("abcd").outputIndex(0).build();
        // Not found twice (the client throws IllegalStateException), then found: 2s + 4s of backoff.
        when(Config.delegate.getUtxoById(any()))
                .thenReturn(Optional.empty(), Optional.empty(), Optional.of(utxo));

        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            var client = context.getBean(UtxoClient.class);

            assertThat(client.getUtxoById(key)).contains(utxo);
            verify(Config.delegate, times(3)).getUtxoById(key);
        }
    }

    @Test
    void keepsSpringRetrysFiveAttemptsAndBackoff() throws Exception {
        for (Method method : List.of(
                RetryableUtxoClient.class.getMethod("getUtxosByIds", List.class),
                RetryableUtxoClient.class.getMethod("getUtxoById", UtxoKey.class),
                RetryableUtxoClient.class.getMethod("getUtxoByAddress", String.class, int.class, int.class))) {
            var retryable = method.getAnnotation(Retryable.class);
            assertThat(retryable).as(method.getName()).isNotNull();
            assertThat(retryable.maxRetries()).as(method.getName()).isEqualTo(4); // + the first call = 5 attempts
            assertThat(retryable.delay()).isEqualTo(2000);
            assertThat(retryable.multiplier()).isEqualTo(2.0);
            assertThat(retryable.includes()).containsExactly(Exception.class);
        }
    }
}
