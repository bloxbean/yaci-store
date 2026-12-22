package com.bloxbean.cardano.yaci.store.account.processor;

import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.account.service.StakeBalanceCleanupLimitProvider;
import com.bloxbean.cardano.yaci.store.account.storage.AccountBalanceStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.util.Pair;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountBalanceHistoryCleanupHelperTest {
    private static final long CUTOFF = 1000;
    private static final List<String> STAKE_ADDRESSES = List.of("stake_x");
    private static final List<Pair<String, String>> ADDRESS_UNITS = List.of(Pair.of("addr_x", "lovelace"));

    private AccountBalanceStorage storage;
    private ObjectProvider<StakeBalanceCleanupLimitProvider> limitProvider;
    private AccountBalanceHistoryCleanupHelper helper;
    private long currentSlot;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        var properties = new AccountStoreProperties();
        properties.setHistoryCleanupEnabled(true);
        currentSlot = CUTOFF + properties.getBalanceCleanupSlotCount();

        storage = mock(AccountBalanceStorage.class);
        when(storage.isBatchDeleteSupported()).thenReturn(true);
        limitProvider = mock(ObjectProvider.class);
        helper = new AccountBalanceHistoryCleanupHelper(storage, properties, limitProvider);
    }

    @Test
    void stakeBalance_usesLimit_whenLimitIsBehindSync() {
        when(limitProvider.getIfAvailable()).thenReturn(() -> 599);

        helper.deleteStakeBalanceBeforeConfirmedSlot(STAKE_ADDRESSES, currentSlot);
        helper.deleteAddressBalanceBeforeConfirmedSlot(ADDRESS_UNITS, currentSlot);

        verify(storage).deleteStakeBalanceBeforeSlotExceptTop(STAKE_ADDRESSES, 599);
        verify(storage).deleteAddressBalanceBeforeSlotExceptTop(ADDRESS_UNITS, CUTOFF);
    }

    @Test
    void stakeBalance_isNotDeleted_whenNothingCanBeDeletedYet() {
        when(limitProvider.getIfAvailable()).thenReturn(() -> -1);

        helper.deleteStakeBalanceBeforeConfirmedSlot(STAKE_ADDRESSES, currentSlot);

        verify(storage, never()).deleteStakeBalanceBeforeSlotExceptTop(anyList(), anyLong());
    }

    @Test
    void stakeBalance_usesSyncCutoff_whenLimitIsAhead() {
        when(limitProvider.getIfAvailable()).thenReturn(() -> 5000);

        helper.deleteStakeBalanceBeforeConfirmedSlot(STAKE_ADDRESSES, currentSlot);

        verify(storage).deleteStakeBalanceBeforeSlotExceptTop(STAKE_ADDRESSES, CUTOFF);
    }

    @Test
    void stakeBalance_usesSyncCutoff_whenThereIsNoLimitProvider() {
        helper.deleteStakeBalanceBeforeConfirmedSlot(STAKE_ADDRESSES, currentSlot);

        verify(storage).deleteStakeBalanceBeforeSlotExceptTop(STAKE_ADDRESSES, CUTOFF);
    }
}
