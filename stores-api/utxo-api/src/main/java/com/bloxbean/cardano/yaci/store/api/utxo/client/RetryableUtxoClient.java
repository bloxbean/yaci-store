package com.bloxbean.cardano.yaci.store.api.utxo.client;

import com.bloxbean.cardano.yaci.store.client.utxo.UtxoClient;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Utxo;
import com.bloxbean.cardano.yaci.store.common.domain.UtxoKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Retryable Utxo client. Makes up to 5 attempts (4 retries) with a backoff delay of 2 sec and multiplier of 2.
 * If the last attempt fails, its exception is thrown, e.g. IllegalStateException for missing utxos.
 * <p>
 * Uses Spring Framework's own retry support ({@code @EnableResilientMethods} in {@link
 * com.bloxbean.cardano.yaci.store.api.utxo.UtxoApiConfiguration}), not spring-retry: Spring Boot 4 no longer
 * manages spring-retry's version.
 */
@Component("retryableUtxoClient")
@Qualifier("retryableUtxoClient")
@Slf4j
public class RetryableUtxoClient implements UtxoClient {
    // spring-retry's maxAttempts = 5 counted the first call; Spring's maxRetries does not.
    static final long MAX_RETRIES = 4;
    static final long DELAY_MS = 2000;
    static final double MULTIPLIER = 2;

    private final UtxoClient delegate;

    public RetryableUtxoClient(UtxoClient utxoClient) {
        this.delegate = utxoClient;
    }

    @Retryable(includes = Exception.class, maxRetries = MAX_RETRIES, delay = DELAY_MS, multiplier = MULTIPLIER)
    @Override
    public List<AddressUtxo> getUtxosByIds(List<UtxoKey> utxoIds) {
        if (log.isDebugEnabled()) {
            log.info("Trying to get utxo by ids.." + utxoIds);
        }

        var utxos = delegate.getUtxosByIds(utxoIds);

        if (utxos.size() != utxoIds.size()) {
            var fetchedUtxoKeys = utxos.stream().map(addressUtxo -> new UtxoKey(addressUtxo.getTxHash(), addressUtxo.getOutputIndex()))
                    .toList();
            var missingKeys = utxoIds.stream().filter(utxoKey -> !fetchedUtxoKeys.contains(utxoKey)).toList();

            throw new IllegalStateException("Utxos not found for all ids : " + missingKeys);
        } else
            return utxos;
    }

    @Retryable(includes = Exception.class, maxRetries = MAX_RETRIES, delay = DELAY_MS, multiplier = MULTIPLIER)
    @Override
    public Optional<AddressUtxo> getUtxoById(UtxoKey utxoId) {
        if (log.isDebugEnabled()) {
            log.info("Trying to get utxo by id.." + utxoId);
        }

        var utxo = delegate.getUtxoById(utxoId);
        if (utxo.isEmpty())
            throw new IllegalStateException("Utxo not found for id" + utxoId);
        else
            return utxo;
    }

    @Retryable(includes = Exception.class, maxRetries = MAX_RETRIES, delay = DELAY_MS, multiplier = MULTIPLIER)
    @Override
    public List<Utxo> getUtxoByAddress(String address, int page, int count) {
        return delegate.getUtxoByAddress(address, page, count);
    }
}
