package com.bloxbean.cardano.yaci.store.blockfrost.transaction.service;

import com.bloxbean.cardano.yaci.store.blockfrost.transaction.mapper.BFTransactionMapper;
import com.bloxbean.cardano.yaci.store.blockfrost.transaction.storage.BFTransactionStorageReader;
import com.bloxbean.cardano.yaci.store.blockfrost.transaction.storage.impl.model.TxRaw;
import com.bloxbean.cardano.yaci.store.epoch.storage.EpochParamStorage;
import com.bloxbean.cardano.yaci.store.metadata.storage.TxMetadataStorageReader;
import com.bloxbean.cardano.yaci.store.mir.storage.MIRStorageReader;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionStorageReader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A failed query behind mir_cert_count or deposit must reach the Blockfrost exception handler (500) instead of
 * being answered as 0.
 */
class BFTransactionServiceDbErrorTest {

    private static final String TX_HASH = "14906bfb8aa50093699cc39e0a587723b72ae34f9e49b8fc1acf992f477dd02b";

    private BFTransactionStorageReader storageReader;
    private MIRStorageReader mirReader;
    private EpochParamStorage epochParamStorage;
    private BFTransactionService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        storageReader = mock(BFTransactionStorageReader.class);
        mirReader = mock(MIRStorageReader.class);
        epochParamStorage = mock(EpochParamStorage.class);
        ObjectProvider<MIRStorageReader> mirProvider = mock(ObjectProvider.class);
        ObjectProvider<EpochParamStorage> epochParamProvider = mock(ObjectProvider.class);
        when(mirProvider.getIfAvailable()).thenReturn(mirReader);
        when(epochParamProvider.getIfAvailable()).thenReturn(epochParamStorage);

        service = new BFTransactionService(storageReader, mock(BFTransactionMapper.class),
                mock(TransactionStorageReader.class), mock(ObjectProvider.class), mirProvider, epochParamProvider);

        TxRaw raw = TxRaw.builder().txHash(TX_HASH).epoch(646).stakeRegCount(1).build();
        when(storageReader.findTransactionByHash(TX_HASH)).thenReturn(Optional.of(raw));
        when(storageReader.findTxOutputAmounts(TX_HASH)).thenReturn(List.of());
        when(mirReader.findMIRsByTxHash(TX_HASH)).thenReturn(List.of());
        when(storageReader.sumDrepDeposit(TX_HASH)).thenReturn(BigInteger.ZERO);
        when(epochParamStorage.getProtocolParams(646)).thenReturn(Optional.empty());
    }

    @Test
    void mirQueryFails_propagates() {
        when(mirReader.findMIRsByTxHash(TX_HASH)).thenThrow(lockError());

        assertThatThrownBy(() -> service.getTransaction(TX_HASH)).isInstanceOf(CannotAcquireLockException.class);
    }

    @Test
    void drepDepositQueryFails_propagates() {
        when(storageReader.sumDrepDeposit(TX_HASH)).thenThrow(lockError());

        assertThatThrownBy(() -> service.getTransaction(TX_HASH)).isInstanceOf(CannotAcquireLockException.class);
    }

    @Test
    void epochParamQueryFails_propagates() {
        when(epochParamStorage.getProtocolParams(646)).thenThrow(lockError());

        assertThatThrownBy(() -> service.getTransaction(TX_HASH)).isInstanceOf(CannotAcquireLockException.class);
    }

    @Test
    void noStakeOrPoolCertificate_doesNotReadEpochParams() {
        TxRaw plain = TxRaw.builder().txHash(TX_HASH).epoch(646).build();
        when(storageReader.findTransactionByHash(TX_HASH)).thenReturn(Optional.of(plain));
        when(epochParamStorage.getProtocolParams(646)).thenThrow(lockError());

        assertThatCode(() -> service.getTransaction(TX_HASH)).doesNotThrowAnyException();
        verify(epochParamStorage, never()).getProtocolParams(anyInt());
    }

    private static CannotAcquireLockException lockError() {
        return new CannotAcquireLockException("canceling statement due to lock timeout");
    }
}
