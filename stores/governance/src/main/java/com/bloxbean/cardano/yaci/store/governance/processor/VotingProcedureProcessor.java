package com.bloxbean.cardano.yaci.store.governance.processor;

import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.Voter;
import com.bloxbean.cardano.yaci.core.model.governance.VoterType;
import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.GovernanceEvent;
import com.bloxbean.cardano.yaci.store.events.domain.TxGovernance;
import com.bloxbean.cardano.yaci.store.governance.domain.VotingProcedure;
import com.bloxbean.cardano.yaci.store.governance.domain.event.DRepVotingEvent;
import com.bloxbean.cardano.yaci.store.governance.storage.VotingProcedureStorage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.bloxbean.cardano.yaci.store.governance.GovernanceStoreConfiguration.STORE_GOVERNANCE_ENABLED;

@Component
@RequiredArgsConstructor
@EnableIf(STORE_GOVERNANCE_ENABLED)
@Slf4j
public class VotingProcedureProcessor {

    private static final Comparator<GovActionId> GOV_ACTION_ID_ORDER = Comparator
            .comparing(GovActionId::getTransactionId)
            .thenComparingInt(GovActionId::getGov_action_index);

    private final VotingProcedureStorage votingProcedureStorage;
    private final ApplicationEventPublisher publisher;

    @EventListener
    @Transactional
    public void handleVotingProcedure(GovernanceEvent governanceEvent) {
        EventMetadata eventMetadata = governanceEvent.getMetadata();

        List<VotingProcedure> votingProcedures = new ArrayList<>();

        for (TxGovernance txGovernance : governanceEvent.getTxGovernanceList()) {
            if (txGovernance.getVotingProcedures() == null) {
                continue;
            }
            int txIndex = txGovernance.getTxIndex();
            int ledgerTxIndex = txGovernance.getLedgerTxIndex();

            Map<Voter, Map<GovActionId, com.bloxbean.cardano.yaci.core.model.governance.VotingProcedure>>
                    voting = txGovernance.getVotingProcedures().getVoting();

            for (var entry : voting.entrySet()) {
                Voter voter = entry.getKey();
                var votingInfoMap = entry.getValue();
                int index = 0;

                // Ledger GovActionId ordering compares transactionId first, then actionIndex.
                var orderedVotingInfo = votingInfoMap.entrySet().stream()
                        .sorted(Map.Entry.comparingByKey(GOV_ACTION_ID_ORDER))
                        .toList();

                for (var votingInfoEntry : orderedVotingInfo) {
                    VotingProcedure votingProcedure = new VotingProcedure();

                    var govActionId = votingInfoEntry.getKey();
                    var votingInfo = votingInfoEntry.getValue();

                    votingProcedure.setId(UUID.randomUUID());
                    votingProcedure.setVoterType(voter.getType());
                    votingProcedure.setVoterHash(voter.getHash());
                    votingProcedure.setIndex(index++);
                    votingProcedure.setVote(votingInfo.getVote());
                    votingProcedure.setTxHash(txGovernance.getTxHash());
                    votingProcedure.setTxIndex(txIndex);
                    votingProcedure.setLedgerTxIndex(ledgerTxIndex);
                    votingProcedure.setGovActionTxHash(govActionId.getTransactionId());
                    votingProcedure.setGovActionIndex(govActionId.getGov_action_index());

                    if (votingInfo.getAnchor() != null) {
                        votingProcedure.setAnchorUrl(votingInfo.getAnchor().getAnchor_url());
                        votingProcedure.setAnchorHash(votingInfo.getAnchor().getAnchor_data_hash());
                    }

                    votingProcedure.setSlot(eventMetadata.getSlot());
                    votingProcedure.setBlockNumber(eventMetadata.getBlock());
                    votingProcedure.setBlockTime(eventMetadata.getBlockTime());
                    votingProcedure.setEpoch(eventMetadata.getEpochNumber());
                    votingProcedures.add(votingProcedure);
                }
            }
        }

        if (!votingProcedures.isEmpty()) {
            votingProcedureStorage.saveAll(votingProcedures);

            publisher.publishEvent(
                    new DRepVotingEvent(eventMetadata, votingProcedures.stream().filter(votingProcedure ->
                            votingProcedure.getVoterType() == VoterType.DREP_KEY_HASH
                                    || votingProcedure.getVoterType() == VoterType.DREP_SCRIPT_HASH).toList()));

        }

    }
}
