package com.bloxbean.cardano.yaci.store.adapot.service;

import com.bloxbean.cardano.yaci.store.account.service.StakeBalanceCleanupLimitProvider;
import com.bloxbean.cardano.yaci.store.adapot.AdaPotProperties;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJobStatus;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJobType;
import com.bloxbean.cardano.yaci.store.adapot.job.storage.AdaPotJobStorage;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The stake snapshot of an epoch is taken by a later AdaPot job, which can be many epochs behind the sync.
 * It needs the latest balance of each address in or before that epoch, so the cleanup must follow the AdaPot
 * progress and not only the sync position.
 */
@Component
@RequiredArgsConstructor
public class AdaPotStakeBalanceCleanupLimitProvider implements StakeBalanceCleanupLimitProvider {
    //Extra epochs kept behind the last completed job, so that recent jobs can run again (e.g. after a rollback)
    static final int SAFE_EPOCHS = 5;

    private final AdaPotProperties adaPotProperties;
    private final AdaPotJobStorage adaPotJobStorage;
    private final EraService eraService;

    @Override
    public long getMaxCleanupSlot() {
        //A native image keeps this bean even if AdaPot is disabled at runtime. No job runs then, so there is no limit.
        if (!adaPotProperties.isEnabled())
            return Long.MAX_VALUE;

        var lastCompletedJob = adaPotJobStorage.getLatestJobByTypeAndStatus(AdaPotJobType.REWARD_CALC, AdaPotJobStatus.COMPLETED);
        var firstNonByronEpoch = eraService.getFirstNonByronEpoch();
        if (lastCompletedJob.isEmpty() || firstNonByronEpoch.isEmpty())
            return -1;

        int epoch = lastCompletedJob.get().getEpoch() - SAFE_EPOCHS;
        if (epoch < firstNonByronEpoch.get())
            return -1;

        //Last slot of the epoch
        return eraService.getShelleyAbsoluteSlot(epoch + 1, 0) - 1;
    }
}
