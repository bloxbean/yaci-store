package com.bloxbean.cardano.yaci.store.adapot.processor;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.yaci.core.model.CredentialType;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.certs.CertificateType;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.store.adapot.domain.EpochStake;
import com.bloxbean.cardano.yaci.store.adapot.service.AdaPotService;
import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.configuration.GenesisConfig;
import com.bloxbean.cardano.yaci.store.events.GenesisBlockEvent;
import com.bloxbean.cardano.yaci.store.events.GenesisStaking;
import com.bloxbean.cardano.yaci.store.staking.domain.Delegation;
import com.bloxbean.cardano.yaci.store.staking.domain.Pool;
import com.bloxbean.cardano.yaci.store.staking.domain.PoolRegistration;
import com.bloxbean.cardano.yaci.store.staking.domain.PoolStatusType;
import com.bloxbean.cardano.yaci.store.staking.domain.StakeRegistrationDetail;
import com.bloxbean.cardano.yaci.store.staking.service.DepositParamService;
import com.bloxbean.cardano.yaci.store.staking.storage.PoolCertificateStorage;
import com.bloxbean.cardano.yaci.store.staking.storage.PoolStorage;
import com.bloxbean.cardano.yaci.store.staking.storage.StakingCertificateStorage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.cardanofoundation.rewards.calculation.domain.EpochCalculationResult;
import org.jooq.DSLContext;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static com.bloxbean.cardano.yaci.store.adapot.AdaPotConfiguration.STORE_ADAPOT_ENABLED;
import static com.bloxbean.cardano.yaci.store.adapot.jooq.Tables.EPOCH_STAKE;
import static com.bloxbean.cardano.yaci.store.common.util.UnitIntervalUtil.safeRatio;

/**
 * This processor is only used for devnets. (e.g; YaciDevKit DevNet)
 * This processor helps to setup pools, delegation, epoch_stake and adapot entry for custom devnet when pool/stake entries
 * are part of shelley-genesis file.
 */
@Component
@RequiredArgsConstructor
@EnableIf(value = STORE_ADAPOT_ENABLED, defaultValue = false)
@Slf4j
public class GenesisPoolProcessor {
    // Synthetic rows created from shelley-genesis use this tx hash. Deposit snapshots
    // exclude it because genesis deposits are seeded into the epoch-0 AdaPot directly.
    private static final String GENESIS_TX_HASH = "Genesis";

    private final StoreProperties storeProperties;
    private final PoolStorage poolStorage;
    private final PoolCertificateStorage poolCertificateStorage;
    private final StakingCertificateStorage stakingCertificateStorage;
    private final GenesisConfig genesisConfig;
    private final AdaPotService adaPotService;
    private final DSLContext dslContext;
    private final DepositParamService depositParamService;

    @EventListener
    @Transactional
    public void handleGenesisPoolRegistration(GenesisBlockEvent genesisBlockEvent) {
        //If genesis block starts with Byron, don't do anything
        if (genesisBlockEvent.getEra().getValue() < Era.Shelley.getValue())
            return;

        var genesisStaking = genesisBlockEvent.getGenesisStaking();
        if (genesisStaking == null)
            return;

        var poolParamsList = genesisStaking.getPools();
        if (poolParamsList == null)
            return;

        String genesisTxHash = GENESIS_TX_HASH;

        //Handle Pool registration
        List<PoolRegistration> poolRegistrations = new ArrayList<>();
        for (int i = 0; i < poolParamsList.size(); i++) {
            var poolParams = poolParamsList.get(i);
            Address rewardAddress = new Address(HexUtil.decodeHexString(poolParams.getRewardAccount()));
            String rewardAddressBech32 = rewardAddress.toBech32();

            BigDecimal marginDecimal = safeRatio(poolParams.getMargin());

            PoolRegistration poolRegistration = PoolRegistration.builder()
                    .txHash(genesisTxHash)
                    .certIndex(i)
                    .txIndex(0)
                    .ledgerTxIndex(0)
                    .poolId(poolParams.getOperator())
                    .vrfKeyHash(poolParams.getVrfKeyHash())
                    .pledge(poolParams.getPledge())
                    .cost(poolParams.getCost())
                    .margin(marginDecimal != null? marginDecimal.doubleValue(): 0.0)
                    .marginNumerator(poolParams.getMargin().getNumerator())
                    .marginDenominator(poolParams.getMargin().getDenominator())
                    .rewardAccount(rewardAddressBech32)
                    .poolOwners(poolParams.getPoolOwners())
                    .relays(poolParams.getRelays())
                    .metadataUrl(poolParams.getPoolMetadataUrl())
                    .metadataHash(poolParams.getPoolMetadataHash())
                    .epoch(genesisBlockEvent.getEpoch())
                    .slot(genesisBlockEvent.getSlot())
                    .blockNumber(genesisBlockEvent.getBlock())
                    .blockHash(genesisBlockEvent.getBlockHash())
                    .blockTime(genesisBlockEvent.getBlockTime())
                    .build();
            poolRegistrations.add(poolRegistration);
        }

        if (poolRegistrations != null && !poolRegistrations.isEmpty())
            poolCertificateStorage.savePoolRegistrations(poolRegistrations);

        // Pools table
        // Devnet genesis pools are not created by on-chain pool registration certificates,
        // but the ledger still tracks their pool deposits. Store the deposit here so later
        // pool retirement and reward paths see the same deposit amount as the Haskell ledger.
        BigInteger poolDeposit = poolParamsList.isEmpty()
                ? BigInteger.ZERO
                : depositParamService.getPoolDeposit(genesisBlockEvent.getEpoch());
        List<Pool> pools = new ArrayList<>();
        for (int i = 0; i < poolParamsList.size(); i++) {
            var poolParams = poolParamsList.get(i);
            Pool pool = Pool.builder()
                    .poolId(poolParams.getOperator())
                    .txHash(genesisTxHash)
                    .certIndex(i)
                    .txIndex(0)
                    .ledgerTxIndex(0)
                    .status(PoolStatusType.REGISTRATION)
                    .amount(poolDeposit)
                    .epoch(genesisBlockEvent.getEpoch())
                    .activeEpoch(0)
                    .registrationSlot(genesisBlockEvent.getSlot()) //This is the registration slot
                    .slot(genesisBlockEvent.getSlot())
                    .blockNumber(genesisBlockEvent.getBlock())
                    .blockHash(genesisBlockEvent.getBlockHash())
                    .blockTime(genesisBlockEvent.getBlockTime())
                    .build();
            pools.add(pool);
        }

        if (pools != null && !pools.isEmpty())
            poolStorage.save(pools);

        // Update delegations
        List<GenesisStaking.Stake> stakes = genesisStaking.getStakes();
        if (stakes == null)
            stakes = List.of();

        // Genesis delegates need synthetic stake registration rows as well as delegation rows.
        // Reward filtering checks the registration table, so without these rows devnet genesis
        // stake would look delegated but unregistered.
        List<Delegation> delegations = new ArrayList<>();
        List<StakeRegistrationDetail> stakeRegistrations = new ArrayList<>();
        for (int i = 0; i < stakes.size(); i++) {
            var stake = stakes.get(i);
            Address address = AddressProvider.getRewardAddress(Credential.fromKey(stake.getStakeKeyHash()),
                    storeProperties.isMainnet() ? Networks.mainnet() : Networks.testnet());
            Delegation delegation = Delegation.builder()
                    .credential(stake.getStakeKeyHash())
                    .credentialType(CredentialType.ADDR_KEYHASH)
                    .address(address.toBech32())
                    .slot(genesisBlockEvent.getSlot())
                    .txHash(genesisTxHash)
                    .certIndex(i)
                    .txIndex(0)
                    .ledgerTxIndex(0)
                    .poolId(stake.getPoolHash())
                    .epoch(genesisBlockEvent.getEpoch())
                    .slot(genesisBlockEvent.getSlot())
                    .blockNumber(genesisBlockEvent.getBlock())
                    .blockHash(genesisBlockEvent.getBlockHash())
                    .blockTime(genesisBlockEvent.getBlockTime())
                    .build();
            delegations.add(delegation);

            StakeRegistrationDetail stakeRegistrationDetail = StakeRegistrationDetail.builder()
                    .credential(stake.getStakeKeyHash())
                    .credentialType(CredentialType.ADDR_KEYHASH)
                    .address(address.toBech32())
                    .slot(genesisBlockEvent.getSlot())
                    .txHash(genesisTxHash)
                    .certIndex(i)
                    .txIndex(0)
                    .ledgerTxIndex(0)
                    .type(CertificateType.STAKE_REGISTRATION)
                    .deposit(depositParamService.getKeyDeposit(0))
                    .epoch(genesisBlockEvent.getEpoch())
                    .blockNumber(genesisBlockEvent.getBlock())
                    .blockHash(genesisBlockEvent.getBlockHash())
                    .blockTime(genesisBlockEvent.getBlockTime())
                    .build();
            stakeRegistrations.add(stakeRegistrationDetail);
        }

        if (delegations != null && !delegations.isEmpty()) {
            stakingCertificateStorage.saveDelegations(delegations);
        }

        if (!stakeRegistrations.isEmpty()) {
            stakingCertificateStorage.saveRegistrations(stakeRegistrations);
        }
    }

    @EventListener
    @Transactional
    public void handleGenesisEpochStake(GenesisBlockEvent genesisBlockEvent) {
        //If genesis block starts with Byron, don't do anything
        if (genesisBlockEvent.getEra().getValue() < Era.Shelley.getValue())
            return;

        var genesisStaking = genesisBlockEvent.getGenesisStaking();
        if (genesisStaking == null)
            return;

        var poolParamsList = genesisStaking.getPools();
        if (poolParamsList == null)
            return;

        List<GenesisStaking.Stake> stakes = genesisStaking.getStakes();
        if (stakes == null)
            stakes = List.of();

        List<EpochStake> epochStakes = stakes.stream()
                .map(stake -> {
                    String poolHash = stake.getPoolHash();
                    Address address = AddressProvider.getRewardAddress(Credential.fromKey(stake.getStakeKeyHash()),
                            storeProperties.isMainnet() ? Networks.mainnet() : Networks.testnet());

                    //Find genesis balance for the stake address
                    var stakeAddrGenesisBalanceAmt = genesisBlockEvent.getGenesisBalances()
                            .stream().filter(genesisBalance -> {
                                try {
                                    String genAddr = genesisBalance.getAddress();
                                    String stakeAddr = AddressProvider.getStakeAddress(new Address(genAddr)).toBech32();
                                    if (address.toBech32().equals(stakeAddr))
                                        return true;
                                } catch (Exception e) {

                                }
                                return false;
                            }).findFirst()
                            .map(genesisBalance -> genesisBalance.getBalance())
                            .orElse(BigInteger.ZERO);

                    EpochStake epochStake = EpochStake.builder()
                            .poolId(poolHash)
                            .address(address.toBech32())
                            .epoch(genesisBlockEvent.getEpoch() - 1)
                            .activeEpoch(genesisBlockEvent.getEpoch() + 1)
                            .delegationEpoch(genesisBlockEvent.getEpoch())
                            .amount(stakeAddrGenesisBalanceAmt)
                            .build();

                    return epochStake;
                }).toList();

        if (epochStakes != null && !epochStakes.isEmpty()) {
            var inserts = epochStakes.stream()
                    .map(epochStake -> {
                        return dslContext.insertInto(EPOCH_STAKE)
                                .set(EPOCH_STAKE.POOL_ID, epochStake.getPoolId())
                                .set(EPOCH_STAKE.ADDRESS, epochStake.getAddress())
                                .set(EPOCH_STAKE.EPOCH, epochStake.getEpoch())
                                .set(EPOCH_STAKE.ACTIVE_EPOCH, epochStake.getActiveEpoch())
                                .set(EPOCH_STAKE.DELEGATION_EPOCH, epochStake.getDelegationEpoch())
                                .set(EPOCH_STAKE.AMOUNT, epochStake.getAmount())
                                .onDuplicateKeyIgnore();
                    }).toList();

            dslContext.batch(inserts).execute();
        }

        //calculate reward for epoch 0
        if (genesisBlockEvent.getEra().getValue() >= Era.Shelley.value) {
            //create adapot
            adaPotService.createAdaPot(0, 0L);

            var totalInitialBalance = genesisBlockEvent.getGenesisBalances()
                    .stream()
                    .map(genesisBalance -> genesisBalance.getBalance())
                    .reduce(BigInteger::add).orElse(BigInteger.ZERO);

            var poolCount = BigInteger.valueOf(poolParamsList.size());
            var stakeCount = BigInteger.valueOf(stakes.size());
            var genesisDeposits = BigInteger.ZERO;
            if (poolCount.signum() > 0 || stakeCount.signum() > 0) {
                var poolDeposit = depositParamService.getPoolDeposit(0);
                var keyDeposit = depositParamService.getKeyDeposit(0);
                genesisDeposits = poolDeposit.multiply(poolCount).add(keyDeposit.multiply(stakeCount));
            }

            // Match the ledger initialization used by Haskell: epoch-0 reserves are based on
            // max supply minus initial UTxO balances. Genesis staking deposits are tracked in
            // the AdaPot deposit field separately, not subtracted from reserves here.
            var reserves = genesisConfig.getMaxLovelaceSupply()
                    .subtract(totalInitialBalance);

            EpochCalculationResult result = EpochCalculationResult.builder()
                    .treasury(BigInteger.ZERO)
                    .reserves(reserves)
                    .totalDistributedRewards(BigInteger.ZERO)
                    .totalPoolRewardsPot(BigInteger.ZERO)
                    .totalUndistributedRewards(BigInteger.ZERO)
                    .build();
            adaPotService.updateAdaPotDeposit(0, genesisDeposits);
            adaPotService.updateAdaPot(0, result);

            //Genesis epoch stakes are the snapshot that is active in epoch 1
            var totalEpochStake = epochStakes.stream()
                    .map(EpochStake::getAmount)
                    .reduce(BigInteger::add)
                    .orElse(null);
            adaPotService.updateTotalEpochStake(0, totalEpochStake);
        }
    }
}
