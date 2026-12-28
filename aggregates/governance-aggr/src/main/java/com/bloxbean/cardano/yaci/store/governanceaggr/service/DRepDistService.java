package com.bloxbean.cardano.yaci.store.governanceaggr.service;

import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJobExtraInfo;
import com.bloxbean.cardano.yaci.store.adapot.job.domain.AdaPotJobType;
import com.bloxbean.cardano.yaci.store.adapot.job.storage.AdaPotJobStorage;
import com.bloxbean.cardano.yaci.store.adapot.storage.PartitionManager;
import com.bloxbean.cardano.yaci.store.client.governance.ProposalStateClient;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.domain.GovActionProposal;
import com.bloxbean.cardano.yaci.store.common.domain.GovActionStatus;
import com.bloxbean.cardano.yaci.store.common.domain.NetworkType;
import com.bloxbean.cardano.yaci.store.common.domain.ProtocolParams;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import com.bloxbean.cardano.yaci.store.dbutils.index.util.DatabaseUtils;
import com.bloxbean.cardano.yaci.store.epoch.domain.EpochParam;
import com.bloxbean.cardano.yaci.store.epoch.processor.EraGenesisProtocolParamsUtil;
import com.bloxbean.cardano.yaci.store.epoch.storage.EpochParamStorage;
import com.bloxbean.cardano.yaci.store.governance.storage.GovActionProposalStorage;
import com.bloxbean.cardano.yaci.store.governanceaggr.GovernanceAggrProperties;
import com.bloxbean.cardano.yaci.store.governanceaggr.domain.GovActionProposalStatus;

import com.bloxbean.cardano.yaci.store.governanceaggr.storage.GovActionProposalStatusStorage;
import com.bloxbean.cardano.yaci.store.governanceaggr.storage.impl.mapper.ProposalMapper;
import com.bloxbean.cardano.yaci.store.governancerules.domain.Proposal;
import com.bloxbean.cardano.yaci.store.governancerules.service.ProposalDropService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@Slf4j
@RequiredArgsConstructor
public class DRepDistService {
    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final EraService eraService;
    private final EpochParamStorage epochParamStorage;
    private final GovActionProposalStatusStorage govActionProposalStatusStorage;
    private final GovActionProposalStorage govActionProposalStorage;
    private final ProposalStateClient proposalStateClient;
    private final ProposalMapper proposalMapper;
    private final StoreProperties storeProperties;
    private final EraGenesisProtocolParamsUtil eraGenesisProtocolParamsUtil;
    private final DRepExpiryService dRepExpiryService;
    private final AdaPotJobStorage adaPotJobStorage;
    private final GovernanceAggrProperties governanceAggrProperties;
    private final PartitionManager partitionManager;
    private final DRepPv9ClearEventCacheService dRepPv9ClearEventCacheService;

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void takeStakeSnapshot(int currentEpoch) {
        //TODO -- As this is prev epoch, we should rename it to prevEpoch later. But as we are referring it as `epoch` in
        //queries, we are keeping it as it is for now.
        int epoch = currentEpoch - 1;

        if (eraService.getEraForEpoch(epoch).getValue() < Era.Conway.getValue()) {
            return;
        }

        partitionManager.ensureDRepDistPartition(currentEpoch);

        boolean isInBootstrapPhase = true;
        int maxBootstrapPhaseEpoch = 0;

        if (isPublicNetwork()) {
            Optional<EpochParam> epochParamOpt = epochParamStorage.getProtocolParams(epoch);

            if (epochParamOpt.isPresent()) {
                var protocolParams = epochParamOpt.get().getParams();
                if (protocolParams.getProtocolMajorVer() >= 10) {
                    isInBootstrapPhase = false;
                    // find max epoch of the bootstrap phase
                    maxBootstrapPhaseEpoch = govActionProposalStatusStorage.findByTypeAndStatusAndEpochLessThan(GovActionType.HARD_FORK_INITIATION_ACTION, GovActionStatus.RATIFIED, epoch)
                            .stream()
                            .sorted(Comparator.comparingInt(GovActionProposalStatus::getEpoch))
                            .toList()
                            .getFirst()
                            .getEpoch();
                }
            }
        } else {
            ProtocolParams genesisProtocolParams = eraGenesisProtocolParamsUtil
                    .getGenesisProtocolParameters(Era.Conway, null, storeProperties.getProtocolMagic())
                    .orElse(null);

            if (genesisProtocolParams != null && genesisProtocolParams.getProtocolMajorVer() >= 10) {
                isInBootstrapPhase = false;
            }
        }

        // The stale reverse-entry bug exists only during bootstrap/PV9. Once PV10 starts,
        // we still need the bootstrap end epoch as an upper bound, but we must not apply
        // this compensation to delegations created after bootstrap.
        int pv9MaxEpoch = isInBootstrapPhase ? epoch : maxBootstrapPhaseEpoch;

        log.info("Taking dRep stake snapshot for epoch : " + currentEpoch);

        String tableType = "";
        //If postgres, set synchronous_commit to off for rest of the transaction
        var dbType = DatabaseUtils.getDbType(jdbcTemplate.getJdbcTemplate().getDataSource()).orElse(null);
        if (dbType == DatabaseUtils.DbType.postgres) {
            jdbcTemplate.update("SET LOCAL synchronous_commit = off", Map.of());
            tableType = "UNLOGGED";
            log.info("Postgres detected. Using UNLOGGED table for temp tables");

            // Increase work_mem for complex DRep distribution queries
            // This setting only affects the current transaction and automatically resets after
            // Only set if configured (null/empty means use PostgreSQL defaults)
            try {
                String workMem = governanceAggrProperties.getDrepDistWorkMem();
                if (workMem != null && !workMem.isBlank()) {
                    jdbcTemplate.update("SET LOCAL work_mem = '" + workMem + "'", Map.of());
                    log.info("Set work_mem to {} for DRep distribution operations", workMem);
                }
            } catch (Exception e) {
                log.warn("Failed to set work_mem: {}. Continuing with default settings.", e.getMessage());
            }
        }

        // Delete existing snapshot data if any for the epoch using jdbc template
        jdbcTemplate.update("delete from drep_dist where epoch = :snapshot_epoch", new MapSqlParameterSource().addValue("snapshot_epoch", currentEpoch));

        //Drop temp tables in parallel
        List<String> dropQueries = List.of(
            "DROP TABLE IF EXISTS ss_drep_ranked_delegations",
            "DROP TABLE IF EXISTS ss_drep_status",
            "DROP TABLE IF EXISTS ss_gov_active_proposal_deposits",
            "DROP TABLE IF EXISTS ss_gov_scheduled_to_drop_proposal_deposits",
            "DROP TABLE IF EXISTS ss_gov_spendable_reward_rest",
            "DROP TABLE IF EXISTS ss_gov_pool_refund_rewards",
            "DROP TABLE IF EXISTS ss_pv9_cleared_addresses"
        );

        for (String query : dropQueries) {
            jdbcTemplate.update(query, Map.of());
        }
        log.info("Dropped existing temp tables for DRep distribution !!!");

        // Get proposals that will be dropped in current epoch
        Set<GovActionId> proposalsToBeDropped = getActiveProposalsScheduledToDrop(currentEpoch);

        String rankedDelegationsQuery = String.format("""
                CREATE %s TABLE ss_drep_ranked_delegations AS
                    WITH ranked AS (
                        SELECT
                            address,
                            drep_id,
                            drep_hash,
                            drep_type,
                            epoch,
                            slot,
                            ledger_tx_index,
                            cert_index,
                            ROW_NUMBER() OVER (
                                PARTITION BY address
                                ORDER BY slot DESC, ledger_tx_index DESC, cert_index DESC
                            ) AS rn
                        FROM
                            delegation_vote
                        WHERE
                            epoch <= :epoch
                    )
                    SELECT
                        address,
                        drep_id,
                        drep_hash,
                        drep_type,
                        epoch,
                        slot,
                        ledger_tx_index,
                        cert_index
                    FROM ranked
                    WHERE rn = 1
                """, tableType);

        String drepStatusQuery = String.format("""
                CREATE %s TABLE ss_drep_status AS
                WITH last_reg AS (
                    SELECT
                        dr.drep_id,
                        dr.drep_hash,
                        dr.cred_type,
                        dr.epoch AS registration_epoch,
                        dr.slot  AS registration_slot,
                        dr.ledger_tx_index  AS registration_ledger_tx_index,
                        dr.cert_index AS registration_cert_index
                    FROM (
                        SELECT
                            drep_id,
                            drep_hash,
                            cred_type,
                            epoch,
                            slot,
                            ledger_tx_index,
                            cert_index,
                            ROW_NUMBER() OVER (
                                PARTITION BY drep_hash, cred_type
                                ORDER BY slot DESC, ledger_tx_index DESC, cert_index DESC
                            ) AS rn
                        FROM drep_registration
                        WHERE epoch <= :epoch
                          AND type = 'REG_DREP_CERT'
                    ) dr
                    WHERE dr.rn = 1
                ),
                last_unreg AS (
                    SELECT
                        du.drep_id,
                        du.drep_hash,
                        du.cred_type,
                        du.epoch AS unregistration_epoch,
                        du.slot  AS unregistration_slot,
                        du.ledger_tx_index  AS unregistration_ledger_tx_index,
                        du.cert_index AS unregistration_cert_index
                    FROM (
                        SELECT
                            drep_id,
                            drep_hash,
                            cred_type,
                            epoch,
                            slot,
                            ledger_tx_index,
                            cert_index,
                            ROW_NUMBER() OVER (
                                PARTITION BY drep_hash, cred_type
                                ORDER BY slot DESC, ledger_tx_index DESC, cert_index DESC
                            ) AS rn
                        FROM drep_registration
                        WHERE epoch <= :epoch
                          AND type = 'UNREG_DREP_CERT'
                    ) du
                    WHERE du.rn = 1
                )
                SELECT
                    d.drep_id,
                    d.drep_hash,
                    d.ledger_tx_index,
                    d.cert_index,
                    d.type,
                    d.slot,
                    COALESCE(lr.cred_type, d.cred_type) AS cred_type,
                    lr.registration_epoch,
                    lr.registration_slot,
                    lr.registration_ledger_tx_index,
                    lr.registration_cert_index,
                    
                    lu.unregistration_epoch,
                    lu.unregistration_slot,
                    lu.unregistration_ledger_tx_index,
                    lu.unregistration_cert_index,
                
                    ROW_NUMBER() OVER (
                        PARTITION BY d.drep_hash, d.cred_type
                        ORDER BY d.slot DESC, d.ledger_tx_index DESC, d.cert_index DESC
                    ) AS rn
                FROM drep_registration d
                LEFT JOIN last_reg lr
                       ON d.drep_hash = lr.drep_hash
                      AND d.cred_type = lr.cred_type
                LEFT JOIN last_unreg lu 
                       ON d.drep_hash = lu.drep_hash
                      AND d.cred_type = lu.cred_type
                WHERE d.epoch <= :epoch
                """, tableType);

        String activeProposalDepositsQuery = String.format("""
                CREATE %s TABLE ss_gov_active_proposal_deposits AS
                select
                      g.return_address,
                      SUM(g.deposit) as deposit
                    from
                      gov_action_proposal g
                      left join gov_action_proposal_status s on g.tx_hash = s.gov_action_tx_hash
                      and g.idx = s.gov_action_index
                    where
                     (s.status = 'ACTIVE'
                     		and g.epoch < :epoch
                     		and s.epoch = :epoch)
                     	or (s.status is null
                     		and g.epoch = :epoch)
                    group by
                      g.return_address
                """, tableType);

        String droppedProposalDepositsQuery;
        if (!proposalsToBeDropped.isEmpty()) {
            String droppedProposals = proposalsToBeDropped.stream()
                    .map(govActionId -> String.format("('%s', %d)",
                            govActionId.getTransactionId(), govActionId.getGov_action_index()))
                    .collect(Collectors.joining(", "));

            droppedProposalDepositsQuery = String.format("""
                    CREATE %s TABLE ss_gov_scheduled_to_drop_proposal_deposits AS
                    select
                          g.return_address,
                          SUM(g.deposit) as deposit
                        from
                          gov_action_proposal g
                          left join gov_action_proposal_status s on g.tx_hash = s.gov_action_tx_hash
                          and g.idx = s.gov_action_index
                        where
                         ((s.status = 'ACTIVE'
                         		and g.epoch < :epoch
                         		and s.epoch = :epoch)
                         	or (s.status is null
                         		and g.epoch = :epoch))
                         and (g.tx_hash, g.idx) IN (%s)
                        group by
                          g.return_address
                    """, tableType, droppedProposals);
        } else {
            // Create empty table if no proposals scheduled to be drop
            droppedProposalDepositsQuery = String.format("""
                    CREATE %s TABLE ss_gov_scheduled_to_drop_proposal_deposits (
                        return_address varchar(255),
                        deposit bigint
                    )
                    """, tableType);
        }

        String spendableRewardRestQuery = String.format("""
                CREATE %s TABLE ss_gov_spendable_reward_rest AS
                select
                    r.address,
                    SUM(r.amount) as withdrawable_reward_rest,
                    :epoch as mark_epoch
                from
                    reward_rest r
                left join ss_last_withdrawal lw on
                    r.address = lw.address
                where
                    (lw.max_slot is null
                        or r.slot > lw.max_slot)
                    and r.spendable_epoch <= :snapshot_epoch
                group by
                    r.address
                """, tableType);

        String poolRefundRewardsQuery = String.format("""
                CREATE %s TABLE ss_gov_pool_refund_rewards AS
                SELECT r.address, SUM(r.amount) AS pool_refund_withdrawable_reward, :epoch as mark_epoch
                FROM reward r
                         LEFT JOIN ss_last_withdrawal lw ON r.address = lw.address
                WHERE (lw.max_slot IS NULL OR r.slot > lw.max_slot)
                  AND r.spendable_epoch <= :snapshot_epoch and r.type = 'refund'
                GROUP BY r.address
                """, tableType);

        // Bootstrap/PV9 had a bug in the DRep reverse index:
        // 1) stake address delegates to old_drep
        // 2) stake address later re-delegates to new_drep
        // 3) old_drep keeps a stale reverse entry for that address
        // 4) when old_drep unregisters, ledger clears the address's forward delegation
        // This temp table finds those addresses so the snapshot does not keep counting the
        // "latest delegation wins" row after ledger has already cleared it. We stop at
        // pv9MaxEpoch because the bug is only relevant during bootstrap/PV9.
        String pv9ClearedAddressesQuery = String.format("""
                CREATE %s TABLE ss_pv9_cleared_addresses AS
                SELECT DISTINCT stale_del.address
                FROM delegation_vote stale_del
                INNER JOIN drep_registration unreg
                    -- Match the exact DRep lifecycle that created the stale reverse entry.
                    ON  unreg.drep_hash   = stale_del.drep_hash
                    AND unreg.cred_type   = stale_del.drep_type
                    AND unreg.type        = 'UNREG_DREP_CERT'
                    AND unreg.epoch      <= :epoch
                    AND unreg.epoch      <= :pv9_max_epoch
                    AND (   unreg.slot > stale_del.slot
                         OR (unreg.slot = stale_del.slot AND unreg.tx_index > stale_del.tx_index)
                         OR (unreg.slot = stale_del.slot AND unreg.tx_index = stale_del.tx_index
                             AND unreg.cert_index > stale_del.cert_index))
                WHERE stale_del.address IS NOT NULL
                AND   stale_del.drep_type NOT IN ('ABSTAIN', 'NO_CONFIDENCE')
                AND   stale_del.epoch <= :pv9_max_epoch
                AND   stale_del.epoch <= :epoch
                -- old_drep must have been registered when stale_del happened; otherwise ledger
                -- would never have inserted this address into old_drep's reverse set.
                AND EXISTS (
                    SELECT 1 FROM drep_registration reg_before_stale
                    WHERE reg_before_stale.drep_hash = stale_del.drep_hash
                    AND   reg_before_stale.cred_type = stale_del.drep_type
                    AND   reg_before_stale.type      = 'REG_DREP_CERT'
                    AND   reg_before_stale.epoch    <= :epoch
                    AND (   reg_before_stale.slot < stale_del.slot
                         OR (reg_before_stale.slot = stale_del.slot
                             AND reg_before_stale.tx_index < stale_del.tx_index)
                         OR (reg_before_stale.slot = stale_del.slot
                             AND reg_before_stale.tx_index = stale_del.tx_index
                             AND reg_before_stale.cert_index < stale_del.cert_index))
                    AND NOT EXISTS (
                        SELECT 1 FROM drep_registration unreg_before_stale
                        WHERE unreg_before_stale.drep_hash = stale_del.drep_hash
                        AND   unreg_before_stale.cred_type = stale_del.drep_type
                        AND   unreg_before_stale.type      = 'UNREG_DREP_CERT'
                        AND   unreg_before_stale.epoch    <= :epoch
                        AND (   unreg_before_stale.slot > reg_before_stale.slot
                             OR (unreg_before_stale.slot = reg_before_stale.slot
                                 AND unreg_before_stale.tx_index > reg_before_stale.tx_index)
                             OR (unreg_before_stale.slot = reg_before_stale.slot
                                 AND unreg_before_stale.tx_index = reg_before_stale.tx_index
                                 AND unreg_before_stale.cert_index > reg_before_stale.cert_index))
                        AND (   unreg_before_stale.slot < stale_del.slot
                             OR (unreg_before_stale.slot = stale_del.slot
                                 AND unreg_before_stale.tx_index < stale_del.tx_index)
                             OR (unreg_before_stale.slot = stale_del.slot
                                 AND unreg_before_stale.tx_index = stale_del.tx_index
                                 AND unreg_before_stale.cert_index < stale_del.cert_index))
                    )
                )
                -- If old_drep was already unregistered once before this UNREG, any later REG
                -- starts a new clean lifecycle. Do not carry a stale entry across lifecycles.
                AND NOT EXISTS (
                    SELECT 1 FROM drep_registration earlier_unreg
                    WHERE earlier_unreg.drep_hash = stale_del.drep_hash
                    AND   earlier_unreg.cred_type = stale_del.drep_type
                    AND   earlier_unreg.type      = 'UNREG_DREP_CERT'
                    AND (   earlier_unreg.slot > stale_del.slot
                         OR (earlier_unreg.slot = stale_del.slot AND earlier_unreg.tx_index > stale_del.tx_index)
                         OR (earlier_unreg.slot = stale_del.slot AND earlier_unreg.tx_index = stale_del.tx_index
                             AND earlier_unreg.cert_index > stale_del.cert_index))
                    AND (   earlier_unreg.slot < unreg.slot
                         OR (earlier_unreg.slot = unreg.slot AND earlier_unreg.tx_index < unreg.tx_index)
                         OR (earlier_unreg.slot = unreg.slot AND earlier_unreg.tx_index = unreg.tx_index
                             AND earlier_unreg.cert_index < unreg.cert_index))
                )
                -- A stake deregistration in the middle only matters if old_drep was still the
                -- latest delegation right before that deregistration. In that case stake_dereg
                -- already removed old_drep normally, so the later old_drep UNREG is not the
                -- PV9 stale-clear event we are trying to reproduce here.
                AND NOT EXISTS (
                    SELECT 1 FROM stake_registration stake_dereg
                    -- Consider only stake deregistrations that happened after stale_del but
                    -- before old_drep was unregistered.
                    WHERE stake_dereg.address = stale_del.address
                    AND   stake_dereg.type    = 'STAKE_DEREGISTRATION'
                    AND   stake_dereg.epoch  <= :epoch
                    AND (   stake_dereg.slot > stale_del.slot
                         OR (stake_dereg.slot = stale_del.slot AND stake_dereg.tx_index > stale_del.tx_index)
                         OR (stake_dereg.slot = stale_del.slot AND stake_dereg.tx_index = stale_del.tx_index
                             AND stake_dereg.cert_index > stale_del.cert_index))
                    AND (   stake_dereg.slot < unreg.slot
                         OR (stake_dereg.slot = unreg.slot AND stake_dereg.tx_index < unreg.tx_index)
                         OR (stake_dereg.slot = unreg.slot AND stake_dereg.tx_index = unreg.tx_index
                             AND stake_dereg.cert_index < unreg.cert_index))
                    AND EXISTS (
                        SELECT 1 FROM delegation_vote current_before_dereg
                        -- Find the delegation that was current immediately before stake_dereg.
                        -- If that current delegation still points to old_drep, then stake_dereg
                        -- already removed old_drep in the normal way.
                        WHERE current_before_dereg.address   = stale_del.address
                        AND   current_before_dereg.drep_hash = stale_del.drep_hash
                        AND   current_before_dereg.drep_type = stale_del.drep_type
                        AND   current_before_dereg.epoch    <= :epoch
                        AND (   current_before_dereg.slot > stale_del.slot
                             OR (current_before_dereg.slot = stale_del.slot
                                 AND current_before_dereg.tx_index > stale_del.tx_index)
                             OR (current_before_dereg.slot = stale_del.slot
                                 AND current_before_dereg.tx_index = stale_del.tx_index
                                 AND current_before_dereg.cert_index >= stale_del.cert_index))
                        AND (   current_before_dereg.slot < stake_dereg.slot
                             OR (current_before_dereg.slot = stake_dereg.slot
                                 AND current_before_dereg.tx_index < stake_dereg.tx_index)
                             OR (current_before_dereg.slot = stake_dereg.slot
                                 AND current_before_dereg.tx_index = stake_dereg.tx_index
                                 AND current_before_dereg.cert_index < stake_dereg.cert_index))
                        AND NOT EXISTS (
                            SELECT 1 FROM delegation_vote later_del
                            -- No later delegation may exist between current_before_dereg and
                            -- stake_dereg; otherwise old_drep was not the current delegation
                            -- at the moment of stake_dereg.
                            WHERE later_del.address = stale_del.address
                            AND   later_del.epoch  <= :epoch
                            AND (   later_del.slot > current_before_dereg.slot
                                 OR (later_del.slot = current_before_dereg.slot
                                     AND later_del.tx_index > current_before_dereg.tx_index)
                                 OR (later_del.slot = current_before_dereg.slot
                                     AND later_del.tx_index = current_before_dereg.tx_index
                                     AND later_del.cert_index > current_before_dereg.cert_index))
                            AND (   later_del.slot < stake_dereg.slot
                                 OR (later_del.slot = stake_dereg.slot
                                     AND later_del.tx_index < stake_dereg.tx_index)
                                 OR (later_del.slot = stake_dereg.slot
                                     AND later_del.tx_index = stake_dereg.tx_index
                                     AND later_del.cert_index < stake_dereg.cert_index))
                        )
                    )
                )
                -- An ABSTAIN / NO_CONFIDENCE step only matters if old_drep was the latest
                -- delegation immediately before it, and old_drep was not added again before
                -- UNREG. In that case the virtual delegation had already removed old_drep, so
                -- old_drep UNREG later is not what cleared this address.
                AND NOT EXISTS (
                    SELECT 1 FROM delegation_vote virt_del
                    -- Consider only virtual delegations that happened after stale_del but
                    -- before old_drep was unregistered.
                    WHERE virt_del.address   = stale_del.address
                    AND   virt_del.drep_type IN ('ABSTAIN', 'NO_CONFIDENCE')
                    AND   virt_del.epoch    <= :epoch
                    AND (   virt_del.slot > stale_del.slot
                         OR (virt_del.slot = stale_del.slot AND virt_del.tx_index > stale_del.tx_index)
                         OR (virt_del.slot = stale_del.slot AND virt_del.tx_index = stale_del.tx_index
                             AND virt_del.cert_index > stale_del.cert_index))
                    AND (   virt_del.slot < unreg.slot
                         OR (virt_del.slot = unreg.slot AND virt_del.tx_index < unreg.tx_index)
                         OR (virt_del.slot = unreg.slot AND virt_del.tx_index = unreg.tx_index
                             AND virt_del.cert_index < unreg.cert_index))
                    AND EXISTS (
                        SELECT 1 FROM delegation_vote prev_del
                        -- prev_del must be the latest delegation before virt_del, and it must
                        -- still point to old_drep. That means virt_del actually displaced
                        -- old_drep from the current forward delegation.
                        WHERE prev_del.address   = stale_del.address
                        AND   prev_del.drep_hash = stale_del.drep_hash
                        AND   prev_del.drep_type = stale_del.drep_type
                        AND   prev_del.epoch    <= :epoch
                        AND (   prev_del.slot < virt_del.slot
                             OR (prev_del.slot = virt_del.slot AND prev_del.tx_index < virt_del.tx_index)
                             OR (prev_del.slot = virt_del.slot AND prev_del.tx_index = virt_del.tx_index
                                 AND prev_del.cert_index < virt_del.cert_index))
                        AND NOT EXISTS (
                            SELECT 1 FROM delegation_vote between_del
                            -- If any delegation exists between prev_del and virt_del, then
                            -- prev_del was not the current delegation right before virt_del.
                            WHERE between_del.address = stale_del.address
                            AND (   between_del.slot > prev_del.slot
                                 OR (between_del.slot = prev_del.slot AND between_del.tx_index > prev_del.tx_index)
                                 OR (between_del.slot = prev_del.slot AND between_del.tx_index = prev_del.tx_index
                                     AND between_del.cert_index > prev_del.cert_index))
                            AND (   between_del.slot < virt_del.slot
                                 OR (between_del.slot = virt_del.slot AND between_del.tx_index < virt_del.tx_index)
                                 OR (between_del.slot = virt_del.slot AND between_del.tx_index = virt_del.tx_index
                                     AND between_del.cert_index < virt_del.cert_index))
                        )
                    )
                    AND NOT EXISTS (
                        SELECT 1 FROM delegation_vote readd_del
                        -- If old_drep was added again after the virtual step and before UNREG,
                        -- then the virtual step did not permanently clear old_drep.
                        WHERE readd_del.address   = stale_del.address
                        AND   readd_del.drep_hash = stale_del.drep_hash
                        AND   readd_del.drep_type = stale_del.drep_type
                        AND   readd_del.epoch    <= :epoch
                        AND (   readd_del.slot > virt_del.slot
                             OR (readd_del.slot = virt_del.slot AND readd_del.tx_index > virt_del.tx_index)
                             OR (readd_del.slot = virt_del.slot AND readd_del.tx_index = virt_del.tx_index
                                 AND readd_del.cert_index > virt_del.cert_index))
                        AND (   readd_del.slot < unreg.slot
                             OR (readd_del.slot = unreg.slot AND readd_del.tx_index < unreg.tx_index)
                             OR (readd_del.slot = unreg.slot AND readd_del.tx_index = unreg.tx_index
                                 AND readd_del.cert_index < unreg.cert_index))
                    )
                )
                -- Any delegation after old_drep UNREG is a brand-new forward pointer and must
                -- stay counted in the snapshot.
                AND NOT EXISTS (
                    SELECT 1 FROM delegation_vote after_del
                    WHERE after_del.address  = stale_del.address
                    AND   after_del.epoch   <= :epoch
                    AND (   after_del.slot > unreg.slot
                         OR (after_del.slot = unreg.slot AND after_del.tx_index > unreg.tx_index)
                         OR (after_del.slot = unreg.slot AND after_del.tx_index = unreg.tx_index
                             AND after_del.cert_index > unreg.cert_index))
                )
                """, tableType);

        List<String> createTableQueries = List.of(
                rankedDelegationsQuery,
                drepStatusQuery,
                activeProposalDepositsQuery,
                droppedProposalDepositsQuery,
                spendableRewardRestQuery,
                poolRefundRewardsQuery
        );

        long start = System.currentTimeMillis();
        var epochParam = new MapSqlParameterSource();
        epochParam.addValue("epoch", epoch);
        epochParam.addValue("snapshot_epoch", currentEpoch);
        epochParam.addValue("pv9_max_epoch", pv9MaxEpoch);

        for (String query : createTableQueries) {
            log.info("Executing query : " + query);
            jdbcTemplate.update(query, epochParam);
            log.info(">> Temp table created for Drep dist query : " + query);
        }
        long end = System.currentTimeMillis();
        log.info(">> Created all temp tables for Drep dist << " + (end - start) + " ms");

        // Create indexes in parallel (if required, otherwise skip this part)
        List<String> createIndexQueries = List.of(
                "CREATE INDEX idx_ss_drep_ranked_delegations_address ON ss_drep_ranked_delegations(address)",
                "CREATE INDEX idx_ss_drep_ranked_delegations_drep_hash ON ss_drep_ranked_delegations(drep_hash)",
                "CREATE INDEX idx_ss_gov_spendable_reward_rest_address ON ss_gov_spendable_reward_rest(address)",
                "CREATE INDEX idx_ss_gov_pool_refund_rewards_address ON ss_gov_pool_refund_rewards(address)",
                "CREATE INDEX idx_ss_drep_status_drep_hash ON ss_drep_status(drep_hash)",
                "CREATE INDEX idx_ss_drep_status_drep_type ON ss_drep_status(type)",
                "CREATE INDEX idx_ss_gov_active_proposal_deposits_ret_address ON ss_gov_active_proposal_deposits(return_address)",
                "CREATE INDEX idx_ss_gov_scheduled_to_drop_proposal_deposits_ret_address ON ss_gov_scheduled_to_drop_proposal_deposits(return_address)"
        );

        start = System.currentTimeMillis();
        for (String indexQuery : createIndexQueries) {
            jdbcTemplate.update(indexQuery, Map.of());
        }
        end = System.currentTimeMillis();
        log.info(">> Indexes created for DRep dist temp tables <<" + (end - start) + " ms");

        // Build the snapshot-specific list of addresses whose visible latest delegation was
        // already cleared by ledger during bootstrap/PV9. While still in bootstrap, use the
        // bounded source query because pv9MaxEpoch is still moving. After bootstrap, reuse the
        // persistent PV9 clear-event cache and only apply the snapshot-dependent after_del check.
        start = System.currentTimeMillis();
        if (isInBootstrapPhase) {
            jdbcTemplate.update(pv9ClearedAddressesQuery, epochParam);
        } else {
            dRepPv9ClearEventCacheService.ensureCacheReady(pv9MaxEpoch);
            dRepPv9ClearEventCacheService.createSnapshotClearedAddressesTable(tableType, epoch, pv9MaxEpoch);
        }
        jdbcTemplate.update("CREATE INDEX idx_ss_pv9_cleared_addresses ON ss_pv9_cleared_addresses(address)", Map.of());
        end = System.currentTimeMillis();
        log.info(">> ss_pv9_cleared_addresses created ({} ms)", end - start);

        String excludeDelegationCondition;

        if (!isInBootstrapPhase) {

            excludeDelegationCondition = """
                and exists (
                    select 1 from ss_drep_status ds
                    where ds.drep_hash = rd.drep_hash
                    and ds.cred_type = rd.drep_type
                    and ds.rn = 1
                    and (ds.type = 'REG_DREP_CERT' or ds.type = 'UPDATE_DREP_CERT')
                    and (
                        -- During the PV9 -> PV10 transition, ledger keeps only bootstrap-era
                        -- forward delegations that point to DReps also registered in bootstrap.
                        (rd.epoch <= :max_bootstrap_phase_epoch
                            and ds.registration_epoch <= :max_bootstrap_phase_epoch)
                        or rd.slot > ds.registration_slot
                        or (rd.slot = ds.registration_slot and rd.ledger_tx_index > ds.registration_ledger_tx_index)
                        or (rd.slot = ds.registration_slot and rd.ledger_tx_index = ds.registration_ledger_tx_index
                            and rd.cert_index > ds.registration_cert_index)
                    )
                    and (
                        ds.unregistration_slot is null
                        or
                        (rd.slot > ds.unregistration_slot
                            or (rd.slot = ds.unregistration_slot and rd.ledger_tx_index > ds.unregistration_ledger_tx_index)
                            or (rd.slot = ds.unregistration_slot and rd.ledger_tx_index = ds.unregistration_ledger_tx_index and rd.cert_index > ds.unregistration_cert_index)
                        )
                        -- Bootstrap-era clears are already modeled by ss_pv9_cleared_addresses.
                        or ds.unregistration_epoch <= :max_bootstrap_phase_epoch
                    )
                )
            """;

        } else {
            excludeDelegationCondition = """
                and exists (
                    select 1 from ss_drep_status ds
                    where ds.drep_hash = rd.drep_hash
                    and ds.cred_type = rd.drep_type
                    and ds.rn = 1 
                    and (ds.type = 'REG_DREP_CERT' or ds.type = 'UPDATE_DREP_CERT')
                )
            """;
        }

        String query1 = """
                  INSERT INTO drep_dist
                  select
                    rd.drep_hash,
                    rd.drep_type,
                    rd.drep_id,
                    sum(
                      COALESCE(sab.quantity, 0) 
                          + COALESCE(r.withdrawable_reward, 0) 
                          + COALESCE(pr.pool_refund_withdrawable_reward, 0)
                          + COALESCE(ir.insta_withdrawable_reward, 0)
                          + COALESCE(apd.deposit, 0)
                          - COALESCE(dpd.deposit, 0)
                          + COALESCE(rr.withdrawable_reward_rest, 0)
                    ),
                    :snapshot_epoch,
                    null,
                    null,
                    NOW()
                  from
                    ss_drep_ranked_delegations rd
                    left join ss_pool_rewards r on rd.address = r.address
                    left join ss_insta_spendable_rewards ir ON rd.address = ir.address
                    left join ss_gov_pool_refund_rewards pr on rd.address = pr.address
                    left join ss_gov_active_proposal_deposits  apd on apd.return_address = rd.address
                    left join ss_gov_scheduled_to_drop_proposal_deposits dpd on dpd.return_address = rd.address
                    left join ss_max_slot_balances msb on msb.address = rd.address
                    left join stake_address_balance sab on msb.address = sab.address and msb.max_slot = sab.slot
                    left join ss_gov_spendable_reward_rest rr ON rd.address = rr.address
                    left join stake_registration sd
                                          ON sd.address = rd.address
                                              AND sd.type = 'STAKE_DEREGISTRATION'
                                              AND sd.epoch <= :epoch
                                              AND (
                                                 sd.slot > rd.slot OR
                                                 (sd.slot = rd.slot AND sd.ledger_tx_index > rd.ledger_tx_index) OR
                                                 (sd.slot = rd.slot AND sd.ledger_tx_index = rd.ledger_tx_index AND sd.cert_index > rd.cert_index)
                                                 )
                  where
                    sd.address IS NULL
                    """ + excludeDelegationCondition + """
                    AND NOT EXISTS (
                        SELECT 1
                        FROM ss_pv9_cleared_addresses ca
                        WHERE ca.address = rd.address
                    )
                  group by
                    rd.drep_hash,
                    rd.drep_type,
                    rd.drep_id
                    """;

        String query2 = """
                  INSERT INTO drep_dist
                  select
                    '00000000000000000000000000000000000000000000000000000000',
                    rd.drep_type,
                    null,
                    sum(
                      COALESCE(sab.quantity, 0)
                          + COALESCE(r.withdrawable_reward, 0) 
                          + COALESCE(ir.insta_withdrawable_reward, 0)
                          + COALESCE(pr.pool_refund_withdrawable_reward, 0) 
                          + COALESCE(apd.deposit, 0)
                          - COALESCE(dpd.deposit, 0)
                          + COALESCE(rr.withdrawable_reward_rest, 0)
                    ),
                    :snapshot_epoch,
                    null, 
                    null,
                    NOW()
                  from
                    ss_drep_ranked_delegations rd
                    left join ss_pool_rewards r on rd.address = r.address
                    left join ss_insta_spendable_rewards ir ON rd.address = ir.address
                    left join ss_gov_pool_refund_rewards pr on rd.address = pr.address
                    left join ss_gov_active_proposal_deposits  apd on apd.return_address = rd.address
                    left join ss_gov_scheduled_to_drop_proposal_deposits dpd on dpd.return_address = rd.address
                    left join ss_max_slot_balances msb on msb.address = rd.address
                    left join stake_address_balance sab on msb.address = sab.address and msb.max_slot = sab.slot
                    left join ss_gov_spendable_reward_rest rr ON rd.address = rr.address
                    left join stake_registration sd
                                          ON sd.address = rd.address
                                              AND sd.type = 'STAKE_DEREGISTRATION'
                                              AND sd.epoch <= :epoch
                                              AND (
                                                 sd.slot > rd.slot OR
                                                 (sd.slot = rd.slot AND sd.ledger_tx_index > rd.ledger_tx_index) OR
                                                 (sd.slot = rd.slot AND sd.ledger_tx_index = rd.ledger_tx_index AND sd.cert_index > rd.cert_index)
                                                 )
                  where
                    (rd.drep_type = 'ABSTAIN' OR rd.drep_type = 'NO_CONFIDENCE') 
                    AND sd.address IS NULL
                    AND NOT EXISTS (
                        SELECT 1
                        FROM ss_pv9_cleared_addresses ca
                        WHERE ca.address = rd.address
                    )
                  group by
                    rd.drep_type
                """;

        var params = new MapSqlParameterSource();
        params.addValue("epoch", epoch);
        params.addValue("snapshot_epoch", currentEpoch);
        if (!isInBootstrapPhase) {
            params.addValue("max_bootstrap_phase_epoch", maxBootstrapPhaseEpoch);
        }

        long t1 = System.currentTimeMillis();
        jdbcTemplate.update(query1, params);
        jdbcTemplate.update(query2, params);

        // update drep expiry
        var startDRepExpiryCalcTime = Instant.now();
        dRepExpiryService.calculateAndUpdateExpiryForEpoch(currentEpoch);
        var endDRepExpiryCalcTime = Instant.now();

        adaPotJobStorage.getJobByTypeAndEpoch(AdaPotJobType.REWARD_CALC, currentEpoch)
                .ifPresent(adaPotJob -> {
                    AdaPotJobExtraInfo extraInfo = adaPotJob.getExtraInfo();

                    if (extraInfo == null) {
                        extraInfo = AdaPotJobExtraInfo.builder()
                                .drepExpiryCalcTime(0L)
                                .govActionStatusCalcTime(0L)
                                .build();
                    }

                    extraInfo.setDrepExpiryCalcTime(endDRepExpiryCalcTime.toEpochMilli() - startDRepExpiryCalcTime.toEpochMilli());
                    adaPotJob.setExtraInfo(extraInfo);

                    adaPotJobStorage.save(adaPotJob);
                });

        long t2 = System.currentTimeMillis();

        log.info("DRep Stake Distribution snapshot for epoch : {} is taken", currentEpoch);
        log.info(">>>>>>>>>>>>>>>>>>>> DRep Stake Distribution Stake Snapshot taken for epoch : {} <<<<<<<<<<<<<<<<<<<<", currentEpoch);
        log.info("Time taken to take DRep Stake Distribution snapshot for epoch : {} is : {} ms", currentEpoch, (t2 - t1));
    }

    private boolean isPublicNetwork() {
        return storeProperties.getProtocolMagic() == Networks.mainnet().getProtocolMagic()
                || storeProperties.getProtocolMagic() == Networks.preprod().getProtocolMagic()
                || storeProperties.getProtocolMagic() == Networks.preview().getProtocolMagic()
                || storeProperties.getProtocolMagic() == NetworkType.SANCHONET.getProtocolMagic();
    }

    private Set<GovActionId> getActiveProposalsScheduledToDrop(int currentEpoch) {
        int prevEpoch = currentEpoch - 1;

        List<GovActionProposal> expiredProposalsInPrevSnapshot = proposalStateClient.getProposalsByStatusAndEpoch(GovActionStatus.EXPIRED, prevEpoch);
        List<Proposal> expiredProposals = expiredProposalsInPrevSnapshot
                .stream()
                .map(proposalMapper::toProposalInGovRule)
                .toList();

        List<GovActionProposal> ratifiedProposalsInPrevSnapshot = proposalStateClient.getProposalsByStatusAndEpoch(GovActionStatus.RATIFIED, prevEpoch);
        List<Proposal> ratifiedProposals = ratifiedProposalsInPrevSnapshot
                .stream()
                .map(proposalMapper::toProposalInGovRule)
                .toList();

        List<GovActionProposal> activeProposalsInPrevEpoch =  getActiveProposalsInEpoch(prevEpoch);
        List<Proposal> activeProposals = activeProposalsInPrevEpoch
                .stream()
                .map(proposalMapper::toProposalInGovRule)
                .toList();

        return new ProposalDropService()
                .getProposalsBeDropped(activeProposals, expiredProposals, ratifiedProposals)
                .stream()
                .map(Proposal::getGovActionId)
                .collect(Collectors.toSet());
    }

    private List<GovActionProposal> getActiveProposalsInEpoch(int epoch) {
        List<GovActionProposal> newProposals = govActionProposalStorage.findByEpoch(epoch)
                .stream()
                .map(proposalMapper::toGovActionProposal)
                .filter(Optional::isPresent)
                .map(Optional::get)
                .toList();

        List<GovActionProposal> activeProposals = proposalStateClient
                .getProposalsByStatusAndEpoch(GovActionStatus.ACTIVE, epoch);

        return Stream.concat(newProposals.stream(), activeProposals.stream()).toList();
    }
}
