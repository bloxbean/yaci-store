package com.bloxbean.cardano.yaci.store.account.processor;

import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.account.service.StakeBalanceCleanupLimitProvider;
import com.bloxbean.cardano.yaci.store.account.storage.AccountBalanceStorage;
import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.util.Pair;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static com.bloxbean.cardano.yaci.store.account.AccountStoreConfiguration.STORE_ACCOUNT_ENABLED;

@Component
@RequiredArgsConstructor
@EnableIf(value = STORE_ACCOUNT_ENABLED, defaultValue = false)
@Slf4j
public class AccountBalanceHistoryCleanupHelper {
    private final AccountBalanceStorage accountBalanceStorage;
    private final AccountStoreProperties accountStoreProperties;
    private final ObjectProvider<StakeBalanceCleanupLimitProvider> stakeBalanceCleanupLimitProvider;

    private final AtomicLong deleteCountAddrBal = new AtomicLong(0);
    private final AtomicLong deleteCountStakeBal = new AtomicLong(0);

    public void deleteAddressBalanceBeforeConfirmedSlot(List<Pair<String, String>> addressUnits, long currentSlot) {
        if (!accountStoreProperties.isHistoryCleanupEnabled())
            return;

        long slot = currentSlot - accountStoreProperties.getBalanceCleanupSlotCount();
        if(slot < 0)
            return;

        log.info("\tDeleting balance history data before : "
                + (accountStoreProperties.getBalanceCleanupSlotCount() / 86400.0) + " days");

        if (accountBalanceStorage.isBatchDeleteSupported()) {
            log.debug("Trying batch delete >>");
            int delCount = accountBalanceStorage.deleteAddressBalanceBeforeSlotExceptTop(addressUnits, slot);
            deleteCountAddrBal.addAndGet(delCount);
        } else {
            addressUnits.forEach(addressUnit -> {
                int delCount = accountBalanceStorage.deleteAddressBalanceBeforeSlotExceptTop(addressUnit.getFirst(), addressUnit.getSecond(), slot);
                deleteCountAddrBal.addAndGet(delCount);
            });

            long count = deleteCountAddrBal.get();
            log.info("\tTotal address balances deleted: " + count);
        }
    }

    public void deleteStakeBalanceBeforeConfirmedSlot(List<String> addresses, long currentSlot) {
        if (!accountStoreProperties.isHistoryCleanupEnabled())
            return;

        long slot = getStakeBalanceCleanupSlot(currentSlot - accountStoreProperties.getBalanceCleanupSlotCount());
        if(slot < 0)
            return;

        if (accountBalanceStorage.isBatchDeleteSupported()) {
            log.debug("Trying batch delete for stake balances>>");
            int delCount = accountBalanceStorage.deleteStakeBalanceBeforeSlotExceptTop(addresses, slot);
            deleteCountStakeBal.addAndGet(delCount);
        } else {
            addresses.forEach(address -> {
                int delCount = accountBalanceStorage.deleteStakeBalanceBeforeSlotExceptTop(address, slot);
                deleteCountStakeBal.addAndGet(delCount);
            });

            long count = deleteCountStakeBal.get();
            //if (count > 0 && count % 10000 == 0)
            log.info("\tTotal stake addr balances deleted: " + count);
        }

    }

    private long getStakeBalanceCleanupSlot(long slot) {
        var limitProvider = stakeBalanceCleanupLimitProvider.getIfAvailable();
        return limitProvider != null ? Math.min(slot, limitProvider.getMaxCleanupSlot()) : slot;
    }
}
