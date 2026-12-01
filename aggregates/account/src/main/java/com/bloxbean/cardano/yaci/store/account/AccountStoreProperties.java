package com.bloxbean.cardano.yaci.store.account;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class AccountStoreProperties {
    private boolean historyCleanupEnabled;
    private boolean balanceAggregationEnabled;

    @Builder.Default
    private int maxBalanceRecordsPerAddressPerBatch = 3;

    @Builder.Default
    private boolean addressBalanceEnabled = true;

    @Builder.Default
    private boolean stakeAddressBalanceEnabled = true;

    @Builder.Default
    private int balanceHistoryCleanupInterval = 300;
    @Builder.Default
    private long balanceCleanupSlotCount = 43200; //2160 blocks
    @Builder.Default
    private long balanceCleanupBatchThreshold = 20000;

    @Builder.Default
    private boolean saveAddressTxAmount = false;
    @Builder.Default
    private boolean addressTxAmountIncludeZeroAmount = false;
    @Builder.Default
    private boolean addressTxAmountExcludeTokenZeroAmount = true;

    @Builder.Default
    private boolean pruningEnabled = false;

    @Builder.Default
    private int pruningBatchSize = 3000;

    @Builder.Default
    private int pruningInterval = 86400;

    @Builder.Default
    private boolean contentAwareRollback = false;

    @Builder.Default
    private boolean currentBalanceEnabled = false;
}
