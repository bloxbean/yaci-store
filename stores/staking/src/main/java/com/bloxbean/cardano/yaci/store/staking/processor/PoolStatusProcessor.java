package com.bloxbean.cardano.yaci.store.staking.processor;

import com.bloxbean.cardano.yaci.core.model.certs.CertificateType;
import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import com.bloxbean.cardano.yaci.store.events.RollbackEvent;
import com.bloxbean.cardano.yaci.store.events.internal.PreCommitEvent;
import com.bloxbean.cardano.yaci.store.events.internal.PreEpochTransitionEvent;
import com.bloxbean.cardano.yaci.store.staking.domain.*;
import com.bloxbean.cardano.yaci.store.staking.domain.event.*;
import com.bloxbean.cardano.yaci.store.staking.service.DepositParamService;
import com.bloxbean.cardano.yaci.store.staking.storage.PoolStorage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import static com.bloxbean.cardano.yaci.store.staking.StakingStoreConfiguration.STORE_STAKING_ENABLED;

// Replay of pool registrations: see PoolStatusProcessorReplayIT
@Component
@RequiredArgsConstructor
@EnableIf(STORE_STAKING_ENABLED)
@Slf4j
public class PoolStatusProcessor {
    private final PoolStorage poolStorage;
    private final DepositParamService depositParamService;
    private final ApplicationEventPublisher publisher;

    private List<StakeRegistrationDetail> stakeKeyRegCache = Collections.synchronizedList(new ArrayList<>());
    private List<StakeRegistrationDetail> stakeKeyDeRegCache = Collections.synchronizedList(new ArrayList<>());

    private List<PoolRegistrationEvent> poolRegistrationsCache = Collections.synchronizedList(new ArrayList<>());
    private List<PoolRetirementEvent> poolRetirementsCache = Collections.synchronizedList(new ArrayList<>());

    @EventListener
    @Transactional
    public void processStakeKeyRegDeregs(StakeRegDeregEvent stakeRegDeregEvent) {
        if (stakeRegDeregEvent.getStakeRegistrationDetails().isEmpty())
            return;

        for (StakeRegistrationDetail stakeRegistrationDetail : stakeRegDeregEvent.getStakeRegistrationDetails()) {
            if (stakeRegistrationDetail.getType() == CertificateType.STAKE_REGISTRATION) {
                stakeKeyRegCache.add(stakeRegistrationDetail);
            } else if (stakeRegistrationDetail.getType() == CertificateType.STAKE_DEREGISTRATION) {
                stakeKeyDeRegCache.add(stakeRegistrationDetail);
            }
        }
    }

    @EventListener
    @Transactional
    public void processPoolRegistrationEvent(PoolRegistrationEvent poolRegistrationEvent) {
        // One event per transaction. A transaction processed again before pre-commit (e.g. after a failed batch)
        // replaces its earlier copy, so its registrations are counted once in StakingDepositEvent.
        var metadata = poolRegistrationEvent.getMetadata();
        var txHash = txHashOf(poolRegistrationEvent);
        synchronized (poolRegistrationsCache) {
            poolRegistrationsCache.removeIf(cached -> cached.getMetadata().getSlot() == metadata.getSlot()
                    && Objects.equals(cached.getMetadata().getBlockHash(), metadata.getBlockHash())
                    && Objects.equals(txHashOf(cached), txHash));
            poolRegistrationsCache.add(poolRegistrationEvent);
        }
    }

    private static String txHashOf(PoolRegistrationEvent event) {
        var registrations = event.getPoolRegistrations();
        return registrations == null || registrations.isEmpty() ? null : registrations.get(0).getTxHash();
    }

    @EventListener
    @Transactional
    public void processPoolRetirementEvent(PoolRetirementEvent poolRetirementEvent) {
        poolRetirementsCache.add(poolRetirementEvent);
    }

    @EventListener
    @Transactional
    public void handleCommitEventToProcessPoolStatus(PreCommitEvent preCommitEvent) {
        //sort based on slot event.getMetadata().getSlot()
        poolRegistrationsCache.sort(Comparator.comparingLong(e -> e.getMetadata().getSlot()));
        poolRetirementsCache.sort(Comparator.comparingLong(e -> e.getMetadata().getSlot()));

        List<Pool> poolRegistrations = new ArrayList<>();
        for (var poolRegistrationEvent : poolRegistrationsCache) {
            var poolRegUpdateList = handlePoolRegistration(poolRegistrationEvent);
            var blockPoolRegistraions = poolRegUpdateList.stream().filter(p -> p.getStatus() == PoolStatusType.REGISTRATION).toList();
            if (!blockPoolRegistraions.isEmpty())
                poolRegistrations.addAll(blockPoolRegistraions);
        }

        for (var poolRetirementEvent : poolRetirementsCache) {
            handlePoolRetirement(poolRetirementEvent);
        }

        var stakingDepositEvent = new StakingDepositEvent(preCommitEvent.getMetadata(), stakeKeyRegCache.size(),
                stakeKeyDeRegCache.size(), poolRegistrations.size());

        //Publish StakingDepositEvent to trigger adapot deposit calculation
        publisher.publishEvent(stakingDepositEvent);

        poolRegistrationsCache.clear();
        poolRetirementsCache.clear();

        stakeKeyRegCache.clear();
        stakeKeyDeRegCache.clear();
    }


    public List<Pool> handlePoolRegistration(PoolRegistrationEvent poolRegistrationEvent) {
        var metadata = poolRegistrationEvent.getMetadata();
        BigInteger ppPoolDeposit = depositParamService.getPoolDeposit(metadata.getEpochNumber());

        //TOD0 -- Should we sort pool registrations based on ledgerTxIndex, certIndex
        poolRegistrationEvent.getPoolRegistrations().sort(Comparator.comparingLong(PoolRegistration::getLedgerTxIndex)
                .thenComparingLong(PoolRegistration::getCertIndex));

        List<Pool> poolRegsUpdates = new ArrayList<>();
        for (var poolRegistration : poolRegistrationEvent.getPoolRegistrations()) {
            var poolId = poolRegistration.getPoolId();
            // Only look at registrations before this certificate. When a block is processed again after a restart,
            // its own row is already stored and must not turn this registration into an update.
            var poolRegistrationOpt = poolStorage.findRecentPoolRegistrationBefore(poolId, metadata.getEpochNumber(),
                    metadata.getSlot(), poolRegistration.getLedgerTxIndex(), poolRegistration.getCertIndex());
            var poolRetiredOpt = poolStorage.findRecentPoolRetired(poolId, metadata.getEpochNumber());

            var poolRegistrationSlot = poolRegistrationOpt.map(Pool::getSlot).orElse(-1L);
            var poolRetiredSlot = poolRetiredOpt.map(Pool::getSlot).orElse(-1L);

            if (poolRegistrationSlot == -1 ||
                    (poolRegistrationSlot != -1 && poolRetiredSlot > poolRegistrationSlot)) { //No registration found || Pool already retired
                var poolStatusRegistration = Pool.builder()
                        .poolId(poolId)
                        .txHash(poolRegistration.getTxHash())
                        .certIndex(poolRegistration.getCertIndex())
                        .txIndex(poolRegistration.getTxIndex())
                        .ledgerTxIndex(poolRegistration.getLedgerTxIndex())
                        .status(PoolStatusType.REGISTRATION)
                        .amount(ppPoolDeposit)
                        .epoch(metadata.getEpochNumber())
                        .activeEpoch(metadata.getEpochNumber() + 2)
                        .registrationSlot(metadata.getSlot()) //This is the registration slot
                        .slot(metadata.getSlot())
                        .blockNumber(metadata.getBlock())
                        .blockHash(metadata.getBlockHash())
                        .blockTime(metadata.getBlockTime())
                        .build();

                poolRegsUpdates.add(poolStatusRegistration);
                poolStorage.save(List.of(poolStatusRegistration));
            } else {
                var poolStatusUpdate = Pool.builder()
                        .poolId(poolId)
                        .txHash(poolRegistration.getTxHash())
                        .certIndex(poolRegistration.getCertIndex())
                        .txIndex(poolRegistration.getTxIndex())
                        .ledgerTxIndex(poolRegistration.getLedgerTxIndex())
                        .status(PoolStatusType.UPDATE)
                        .amount(BigInteger.ZERO)
                        .epoch(metadata.getEpochNumber())
                        .activeEpoch(metadata.getEpochNumber() + 3)
                        .registrationSlot(poolRegistrationSlot)
                        .slot(metadata.getSlot())
                        .blockNumber(metadata.getBlock())
                        .blockHash(metadata.getBlockHash())
                        .blockTime(metadata.getBlockTime())
                        .build();

                poolRegsUpdates.add(poolStatusUpdate);
                poolStorage.save(List.of(poolStatusUpdate));
            }
        }

        return poolRegsUpdates;
    }

    public void handlePoolRetirement(PoolRetirementEvent poolRetirementEvent) {
        var metadata = poolRetirementEvent.getMetadata();

        //TODO -- should we sort pool retirements based on ledgerTxIndex, certIndex
        poolRetirementEvent.getPoolRetirements().sort(Comparator.comparingLong(PoolRetirement::getLedgerTxIndex)
                .thenComparingLong(PoolRetirement::getCertIndex));

        for (var poolRetirement : poolRetirementEvent.getPoolRetirements()) {
            var poolId = poolRetirement.getPoolId();
            var poolRegistrationSlot = poolStorage.findRecentPoolRegistration(poolId, metadata.getEpochNumber())
                    .map(p -> p.getSlot())
                    .orElse(-1L);

            var poolRetiring = Pool.builder()
                    .poolId(poolId)
                    .txHash(poolRetirement.getTxHash())
                    .certIndex(poolRetirement.getCertIndex())
                    .txIndex(poolRetirement.getTxIndex())
                    .ledgerTxIndex(poolRetirement.getLedgerTxIndex())
                    .status(PoolStatusType.RETIRING)
                    .amount(BigInteger.ZERO)
                    .epoch(metadata.getEpochNumber())
                    .retireEpoch(poolRetirement.getRetirementEpoch())
                    .registrationSlot(poolRegistrationSlot)
                    .slot(metadata.getSlot())
                    .blockNumber(metadata.getBlock())
                    .blockHash(metadata.getBlockHash())
                    .blockTime(metadata.getBlockTime())
                    .build();

            poolStorage.save(List.of(poolRetiring));
        }
    }

    @EventListener
    @Transactional
    public void handlePoolRetirementsDuringEpochChange(PreEpochTransitionEvent epochChangeEvent) {
        var metadata = epochChangeEvent.getMetadata();

        log.info("Processing pool retirement for epoch: " + epochChangeEvent.getEpoch());

        var newEpoch = epochChangeEvent.getEpoch();

        //TODO -- check how to handle error conditions like restart
        if (epochChangeEvent.getPreviousEpoch() == null) {
            return;
        }

        //Find pool retirements
        List<Pool> retiringPools = poolStorage.findRetiringPools(newEpoch);
        if (retiringPools.size() == 0) {
            log.info("Retiring pools size : " + retiringPools.size() + ", epoch: " + newEpoch);
            return;
        }

        var poolDeposit = depositParamService.getPoolDeposit(newEpoch); //TODO -- Get amount from pool's registration

        List<Pool> retiredPools = new ArrayList<>();
        //Create retired pool status
        for (Pool retirement : retiringPools) {
            var retiredPool = Pool.builder()
                    .poolId(retirement.getPoolId())
                    .txHash(retirement.getTxHash())
                    .certIndex(retirement.getCertIndex())
                    //Sort before every certificate in this block, e.g. a re-registration in tx 0
                    .txIndex(-1)
                    .ledgerTxIndex(-1)
                    .status(PoolStatusType.RETIRED)
                    .amount(poolDeposit)
                    .epoch(newEpoch)
                    .retireEpoch(newEpoch)
                    .registrationSlot(retirement.getRegistrationSlot())
                    .slot(metadata.getSlot())
                    .blockHash(metadata.getBlockHash())
                    .blockNumber(metadata.getBlock())
                    .blockTime(metadata.getBlockTime())
                    .build();

            retiredPools.add(retiredPool);
        }

        poolStorage.save(retiredPools);

        //Publish PoolRetiredEvent to trigger adapot refund calculation
        publisher.publishEvent(new PoolRetiredEvent(metadata, retiredPools));
    }

    @EventListener
    @Transactional
    public void handleRollback(RollbackEvent rollbackEvent) {
        // Events cached for blocks that were not committed must not be counted or saved at the next pre-commit.
        // A restart also publishes a rollback event before it processes blocks again.
        poolRegistrationsCache.clear();
        poolRetirementsCache.clear();
        stakeKeyRegCache.clear();
        stakeKeyDeRegCache.clear();

        long rollBackToSlot = rollbackEvent.getRollbackTo().getSlot();
        int deleted = poolStorage.deleteBySlotGreaterThan(rollBackToSlot);
        log.info("Rollback -- {} pool records", deleted);
    }
}
