package com.bloxbean.cardano.yaci.store.adapot.service;

import com.bloxbean.cardano.yaci.store.adapot.AdaPotProperties;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJob;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJobStatus;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJobType;
import com.bloxbean.cardano.yaci.store.adapot.job.storage.AdaPotJobStorage;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdaPotStakeBalanceCleanupLimitProviderTest {
    private AdaPotProperties adaPotProperties;
    private AdaPotJobStorage adaPotJobStorage;
    private EraService eraService;
    private AdaPotStakeBalanceCleanupLimitProvider provider;

    @BeforeEach
    void setUp() {
        adaPotProperties = AdaPotProperties.builder().enabled(true).build();
        adaPotJobStorage = mock(AdaPotJobStorage.class);
        eraService = mock(EraService.class);
        when(eraService.getFirstNonByronEpoch()).thenReturn(Optional.of(4)); //preprod
        provider = new AdaPotStakeBalanceCleanupLimitProvider(adaPotProperties, adaPotJobStorage, eraService);
    }

    @Test
    void returnsLastSlotOfEpochFiveBehindLastCompletedJob() {
        lastCompletedJob(28);
        when(eraService.getShelleyAbsoluteSlot(24, 0)).thenReturn(8_726_400L);

        assertThat(provider.getMaxCleanupSlot()).isEqualTo(8_726_399L); //last slot of epoch 23
    }

    @Test
    void returnsMinusOne_whenNoJobHasCompleted() {
        when(adaPotJobStorage.getLatestJobByTypeAndStatus(AdaPotJobType.REWARD_CALC, AdaPotJobStatus.COMPLETED))
                .thenReturn(Optional.empty());

        assertThat(provider.getMaxCleanupSlot()).isEqualTo(-1);
    }

    @Test
    void returnsMinusOne_whenLimitWouldBeInByron() {
        lastCompletedJob(8); //8 - 5 = 3

        assertThat(provider.getMaxCleanupSlot()).isEqualTo(-1);
    }

    @Test
    void returnsMinusOne_whenOnlyByronIsSynced() {
        lastCompletedJob(28);
        when(eraService.getFirstNonByronEpoch()).thenReturn(Optional.empty());

        assertThat(provider.getMaxCleanupSlot()).isEqualTo(-1);
    }

    @Test
    void returnsNoLimit_whenAdaPotIsDisabledAtRuntime() {
        adaPotProperties.setEnabled(false);

        assertThat(provider.getMaxCleanupSlot()).isEqualTo(Long.MAX_VALUE);
    }

    private void lastCompletedJob(int epoch) {
        when(adaPotJobStorage.getLatestJobByTypeAndStatus(AdaPotJobType.REWARD_CALC, AdaPotJobStatus.COMPLETED))
                .thenReturn(Optional.of(AdaPotJob.builder().epoch(epoch).build()));
    }
}
