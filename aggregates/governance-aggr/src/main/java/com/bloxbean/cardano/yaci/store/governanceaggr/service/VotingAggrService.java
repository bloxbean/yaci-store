package com.bloxbean.cardano.yaci.store.governanceaggr.service;

import com.bloxbean.cardano.yaci.core.model.certs.CertificateType;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredType;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.Vote;
import com.bloxbean.cardano.yaci.core.model.governance.VoterType;
import com.bloxbean.cardano.yaci.store.governance.domain.VotingProcedure;
import com.bloxbean.cardano.yaci.store.governance.storage.impl.mapper.VotingProcedureMapper;
import com.bloxbean.cardano.yaci.store.governance.storage.impl.repository.VotingProcedureRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.Row2;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.bloxbean.cardano.yaci.store.adapot.jooq.Tables.EPOCH_STAKE;
import static com.bloxbean.cardano.yaci.store.governance.jooq.Tables.DREP_REGISTRATION;
import static com.bloxbean.cardano.yaci.store.governance.jooq.Tables.VOTING_PROCEDURE;
import static com.bloxbean.cardano.yaci.store.governance_aggr.jooq.Tables.DREP_DIST;
import static org.jooq.impl.DSL.*;

@Service
@Slf4j
@RequiredArgsConstructor
/*
   Retrieves latest voting procedures per voter group
 */
public class VotingAggrService {

    private final DSLContext dsl;
    private final VotingProcedureRepository votingProcedureRepository;
    private final VotingProcedureMapper votingProcedureMapper;

    /**
     * Retrieve the latest voting procedures by Stake Pool Operators (SPOs)
     * for the given list of governance action IDs, at or before the specified epoch.
     *
     * @param epoch        the specified epoch
     * @param govActionIds list of governance action IDs
     * @return list of {@link VotingProcedure} for each SPO and governance action ID
     */
    @Transactional
    public List<VotingProcedure> getVotesBySPO(int epoch, List<GovActionId> govActionIds) {
        if (govActionIds == null || govActionIds.isEmpty()) {
            return List.of();
        }

        List<Row2<String, Integer>> govActionPairs = govActionIds.stream()
                .map(id -> row(id.getTransactionId(), id.getGov_action_index()))
                .collect(Collectors.toList());

        var rankedVoteQuery = select(
                VOTING_PROCEDURE.TX_HASH.as("tx_hash"),
                VOTING_PROCEDURE.VOTER_HASH.as("voter_hash"),
                VOTING_PROCEDURE.VOTER_TYPE.as("voter_type"),
                VOTING_PROCEDURE.GOV_ACTION_TX_HASH.as("gov_action_tx_hash"),
                VOTING_PROCEDURE.GOV_ACTION_INDEX.as("gov_action_index"),
                rowNumber()
                        .over(partitionBy(
                                VOTING_PROCEDURE.VOTER_HASH,
                                VOTING_PROCEDURE.VOTER_TYPE,
                                VOTING_PROCEDURE.GOV_ACTION_TX_HASH,
                                VOTING_PROCEDURE.GOV_ACTION_INDEX
                        ).orderBy(
                                VOTING_PROCEDURE.SLOT.desc(),
                                VOTING_PROCEDURE.LEDGER_TX_INDEX.desc(),
                                VOTING_PROCEDURE.IDX.desc()
                        ))
                        .as("vote_rank")
        )
                .from(VOTING_PROCEDURE)
                .where(VOTING_PROCEDURE.EPOCH.le(epoch))
                .and(row(VOTING_PROCEDURE.GOV_ACTION_TX_HASH, VOTING_PROCEDURE.GOV_ACTION_INDEX).in(govActionPairs))
                .and(VOTING_PROCEDURE.VOTER_TYPE.eq("STAKING_POOL_KEY_HASH"));

        var rankedVote = table(name("ranked_vote"));

        var vTxHash = field(name("ranked_vote", "tx_hash"), String.class);
        var vVoterHash = field(name("ranked_vote", "voter_hash"), String.class);
        var vVoterType = field(name("ranked_vote", "voter_type"), String.class);
        var vGovActionTxHash = field(name("ranked_vote", "gov_action_tx_hash"), String.class);
        var vGovActionIndex = field(name("ranked_vote", "gov_action_index"), Integer.class);
        var vVoteRank = field(name("ranked_vote", "vote_rank"), Integer.class);

        Result<Record> result = dsl.with("ranked_vote").as(rankedVoteQuery)
                .select(VOTING_PROCEDURE.fields())
                .from(VOTING_PROCEDURE)
                .join(rankedVote)
                .on(VOTING_PROCEDURE.TX_HASH.eq(vTxHash)
                        .and(VOTING_PROCEDURE.VOTER_HASH.eq(vVoterHash))
                        .and(VOTING_PROCEDURE.VOTER_TYPE.eq(vVoterType))
                        .and(VOTING_PROCEDURE.GOV_ACTION_TX_HASH.eq(vGovActionTxHash))
                        .and(VOTING_PROCEDURE.GOV_ACTION_INDEX.eq(vGovActionIndex))
                        .and(vVoteRank.eq(1)))
                .andExists(
                        selectOne()
                                .from(EPOCH_STAKE)
                                .where(EPOCH_STAKE.POOL_ID.eq(VOTING_PROCEDURE.VOTER_HASH))
                                .and(EPOCH_STAKE.EPOCH.eq(epoch))
                )
                .fetch();

        return mapToVotingProcedures(result);
    }

    /**
     * Retrieve the latest voting procedures by Constitutional Committee members
     * for the given list of governance action IDs, at or before the specified epoch.
     *
     * @param epoch            the specified epoch
     * @param govActionIds     list of governance action IDs
     * @param committeeHotKeys list of committee hot key hashes
     * @return list of {@link VotingProcedure} for committee members
     */
    @Transactional
    public List<VotingProcedure> getVotesByCommittee(int epoch, List<GovActionId> govActionIds, List<String> committeeHotKeys) {
        if (govActionIds == null || govActionIds.isEmpty()) {
            return List.of();
        }

        List<Row2<String, Integer>> govActionPairs = govActionIds.stream()
                .map(id -> row(id.getTransactionId(), id.getGov_action_index()))
                .collect(Collectors.toList());

        var rankedVoteQuery = select(
                VOTING_PROCEDURE.TX_HASH.as("tx_hash"),
                VOTING_PROCEDURE.VOTER_HASH.as("voter_hash"),
                VOTING_PROCEDURE.VOTER_TYPE.as("voter_type"),
                VOTING_PROCEDURE.GOV_ACTION_TX_HASH.as("gov_action_tx_hash"),
                VOTING_PROCEDURE.GOV_ACTION_INDEX.as("gov_action_index"),
                rowNumber()
                        .over(partitionBy(
                                VOTING_PROCEDURE.VOTER_HASH,
                                VOTING_PROCEDURE.VOTER_TYPE,
                                VOTING_PROCEDURE.GOV_ACTION_TX_HASH,
                                VOTING_PROCEDURE.GOV_ACTION_INDEX
                        ).orderBy(
                                VOTING_PROCEDURE.SLOT.desc(),
                                VOTING_PROCEDURE.LEDGER_TX_INDEX.desc(),
                                VOTING_PROCEDURE.IDX.desc()
                        ))
                        .as("vote_rank")
        )
                .from(VOTING_PROCEDURE)
                .where(VOTING_PROCEDURE.EPOCH.le(epoch))
                .and(row(VOTING_PROCEDURE.GOV_ACTION_TX_HASH, VOTING_PROCEDURE.GOV_ACTION_INDEX).in(govActionPairs))
                .and(VOTING_PROCEDURE.VOTER_TYPE.in(
                        "CONSTITUTIONAL_COMMITTEE_HOT_SCRIPT_HASH",
                        "CONSTITUTIONAL_COMMITTEE_HOT_KEY_HASH"
                ))
                .and(VOTING_PROCEDURE.VOTER_HASH.in(committeeHotKeys));

        var rankedVote = table(name("ranked_vote"));

        var vTxHash = field(name("ranked_vote", "tx_hash"), String.class);
        var vVoterHash = field(name("ranked_vote", "voter_hash"), String.class);
        var vVoterType = field(name("ranked_vote", "voter_type"), String.class);
        var vGovActionTxHash = field(name("ranked_vote", "gov_action_tx_hash"), String.class);
        var vGovActionIndex = field(name("ranked_vote", "gov_action_index"), Integer.class);
        var vVoteRank = field(name("ranked_vote", "vote_rank"), Integer.class);

        Result<Record> result = dsl.with("ranked_vote").as(rankedVoteQuery)
                .select(VOTING_PROCEDURE.fields())
                .from(VOTING_PROCEDURE)
                .join(rankedVote)
                .on(VOTING_PROCEDURE.TX_HASH.eq(vTxHash)
                        .and(VOTING_PROCEDURE.VOTER_HASH.eq(vVoterHash))
                        .and(VOTING_PROCEDURE.VOTER_TYPE.eq(vVoterType))
                        .and(VOTING_PROCEDURE.GOV_ACTION_TX_HASH.eq(vGovActionTxHash))
                        .and(VOTING_PROCEDURE.GOV_ACTION_INDEX.eq(vGovActionIndex))
                        .and(vVoteRank.eq(1)))
                .fetch();

        return mapToVotingProcedures(result);
    }

    /**
     * Retrieve the latest voting procedures by Delegated Representatives (DReps)
     * for the given list of governance action IDs, at or before the specified epoch.
     *
     * @param epoch        the specified epoch
     * @param govActionIds list of governance action IDs
     * @return list of {@link VotingProcedure} for each DRep and governance action ID
     */

    @Transactional
    public List<VotingProcedure> getVotesByDRep(int epoch, List<GovActionId> govActionIds) {
        if (govActionIds == null || govActionIds.isEmpty()) {
            return List.of();
        }

        List<Row2<String, Integer>> govActionPairs = govActionIds.stream()
                .map(id -> row(id.getTransactionId(), id.getGov_action_index()))
                .collect(Collectors.toList());

        var dRepUnregistration = DREP_REGISTRATION.as("drep_unregistration");
        var dRepCredentialType = decode()
                .value(VOTING_PROCEDURE.VOTER_TYPE)
                .when(VoterType.DREP_KEY_HASH.name(), StakeCredType.ADDR_KEYHASH.name())
                .when(VoterType.DREP_SCRIPT_HASH.name(), StakeCredType.SCRIPTHASH.name());

        // An unregistration invalidates a DRep's votes from earlier transactions and all of its
        // votes in the same transaction:
        // https://github.com/IntersectMBO/cardano-ledger/blob/15eee8cb0adfe94f8e26a7057b734b85ff8ee94e/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs#L610-L625
        var unregistrationAtOrAfterVote = dRepUnregistration.SLOT.gt(VOTING_PROCEDURE.SLOT)
                .or(dRepUnregistration.SLOT.eq(VOTING_PROCEDURE.SLOT)
                        .and(dRepUnregistration.LEDGER_TX_INDEX.gt(VOTING_PROCEDURE.LEDGER_TX_INDEX)))
                .or(dRepUnregistration.SLOT.eq(VOTING_PROCEDURE.SLOT)
                        .and(dRepUnregistration.LEDGER_TX_INDEX.eq(VOTING_PROCEDURE.LEDGER_TX_INDEX))
                        .and(dRepUnregistration.TX_HASH.eq(VOTING_PROCEDURE.TX_HASH)));

        var rankedEffectiveVoteQuery = select(
                VOTING_PROCEDURE.TX_HASH.as("tx_hash"),
                VOTING_PROCEDURE.VOTER_HASH.as("voter_hash"),
                VOTING_PROCEDURE.VOTER_TYPE.as("voter_type"),
                VOTING_PROCEDURE.GOV_ACTION_TX_HASH.as("gov_action_tx_hash"),
                VOTING_PROCEDURE.GOV_ACTION_INDEX.as("gov_action_index"),
                rowNumber()
                        .over(partitionBy(
                                VOTING_PROCEDURE.VOTER_HASH,
                                VOTING_PROCEDURE.VOTER_TYPE,
                                VOTING_PROCEDURE.GOV_ACTION_TX_HASH,
                                VOTING_PROCEDURE.GOV_ACTION_INDEX
                        ).orderBy(
                                VOTING_PROCEDURE.SLOT.desc(),
                                VOTING_PROCEDURE.LEDGER_TX_INDEX.desc(),
                                VOTING_PROCEDURE.IDX.desc()
                        ))
                        .as("vote_rank")
        )
                .from(VOTING_PROCEDURE)
                .where(VOTING_PROCEDURE.EPOCH.le(epoch))
                .and(row(VOTING_PROCEDURE.GOV_ACTION_TX_HASH, VOTING_PROCEDURE.GOV_ACTION_INDEX).in(govActionPairs))
                .and(VOTING_PROCEDURE.VOTER_TYPE.in("DREP_KEY_HASH", "DREP_SCRIPT_HASH"))
                .andNotExists(
                        selectOne()
                                .from(dRepUnregistration)
                                .where(dRepUnregistration.DREP_HASH.eq(VOTING_PROCEDURE.VOTER_HASH))
                                .and(dRepUnregistration.CRED_TYPE.eq(dRepCredentialType))
                                .and(dRepUnregistration.TYPE.eq(CertificateType.UNREG_DREP_CERT.name()))
                                .and(dRepUnregistration.EPOCH.le(epoch))
                                .and(unregistrationAtOrAfterVote)
                );

        var rankedEffectiveVote = table(name("ranked_effective_vote"));

        var vTxHash = field(name("ranked_effective_vote", "tx_hash"), String.class);
        var vVoterHash = field(name("ranked_effective_vote", "voter_hash"), String.class);
        var vVoterType = field(name("ranked_effective_vote", "voter_type"), String.class);
        var vGovActionTxHash = field(name("ranked_effective_vote", "gov_action_tx_hash"), String.class);
        var vGovActionIndex = field(name("ranked_effective_vote", "gov_action_index"), Integer.class);
        var vVoteRank = field(name("ranked_effective_vote", "vote_rank"), Integer.class);

        Result<Record> result = dsl.with("ranked_effective_vote").as(rankedEffectiveVoteQuery)
                .select(VOTING_PROCEDURE.fields())
                .from(VOTING_PROCEDURE)
                .join(rankedEffectiveVote)
                .on(VOTING_PROCEDURE.TX_HASH.eq(vTxHash)
                        .and(VOTING_PROCEDURE.VOTER_HASH.eq(vVoterHash))
                        .and(VOTING_PROCEDURE.VOTER_TYPE.eq(vVoterType))
                        .and(VOTING_PROCEDURE.GOV_ACTION_TX_HASH.eq(vGovActionTxHash))
                        .and(VOTING_PROCEDURE.GOV_ACTION_INDEX.eq(vGovActionIndex))
                        .and(vVoteRank.eq(1)))
                .andExists(
                        selectOne()
                                .from(DREP_DIST)
                                .where(DREP_DIST.DREP_HASH.eq(VOTING_PROCEDURE.VOTER_HASH))
                                .and(DREP_DIST.DREP_TYPE.eq(dRepCredentialType))
                                .and(DREP_DIST.EPOCH.eq(epoch + 1))
                )
                .fetch();

        return mapToVotingProcedures(result);
    }

    @Transactional(readOnly = true)
    public List<VotingProcedure> getVotesByVoterTypesInEpoch(List<VoterType> voterTypes, int epoch) {
        return votingProcedureRepository.findByVoterTypeInAndEpochEquals(voterTypes, epoch)
                .stream()
                .map(votingProcedureMapper::toVotingProcedure)
                .toList();
    }

    private List<VotingProcedure> mapToVotingProcedures(Result<Record> result) {
        return result.map(record -> {
            //TODO: For mysql the id value is currently returned as null as column type is binary(16) for mysql
            var id = record.get(VOTING_PROCEDURE.ID, String.class);
            var uuid = id != null? UUID.fromString(id): null;

            return VotingProcedure.builder()
                    .id(uuid)
                    .txHash(record.get(VOTING_PROCEDURE.TX_HASH, String.class))
                    .index(record.get(VOTING_PROCEDURE.IDX, Long.class))
                    .slot(record.get(VOTING_PROCEDURE.SLOT, Long.class))
                    .voterType(VoterType.valueOf(record.get(VOTING_PROCEDURE.VOTER_TYPE, String.class)))
                    .voterHash(record.get(VOTING_PROCEDURE.VOTER_HASH, String.class))
                    .govActionTxHash(record.get(VOTING_PROCEDURE.GOV_ACTION_TX_HASH, String.class))
                    .govActionIndex(record.get(VOTING_PROCEDURE.GOV_ACTION_INDEX, Integer.class))
                    .vote(record.get(VOTING_PROCEDURE.VOTE, String.class) != null ? Vote.valueOf(record.get(VOTING_PROCEDURE.VOTE, String.class)) : null)
                    .anchorUrl(record.get(VOTING_PROCEDURE.ANCHOR_URL, String.class))
                    .anchorHash(record.get(VOTING_PROCEDURE.ANCHOR_HASH, String.class))
                    .epoch(record.get(VOTING_PROCEDURE.EPOCH, Integer.class))
                    .build();
        });
    }
}
