package com.bloxbean.cardano.yaci.store.governance.processor;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Credential;
import com.bloxbean.cardano.yaci.core.model.CredentialType;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.core.model.certs.AuthCommitteeHotCert;
import com.bloxbean.cardano.yaci.core.model.certs.Certificate;
import com.bloxbean.cardano.yaci.core.model.certs.RegDrepCert;
import com.bloxbean.cardano.yaci.core.model.certs.ResignCommitteeColdCert;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredType;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredential;
import com.bloxbean.cardano.yaci.core.model.certs.UnregDrepCert;
import com.bloxbean.cardano.yaci.core.model.certs.UpdateDrepCert;
import com.bloxbean.cardano.yaci.core.model.certs.VoteDelegCert;
import com.bloxbean.cardano.yaci.core.model.governance.Drep;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.ProposalProcedure;
import com.bloxbean.cardano.yaci.core.model.governance.Vote;
import com.bloxbean.cardano.yaci.core.model.governance.Voter;
import com.bloxbean.cardano.yaci.core.model.governance.VoterType;
import com.bloxbean.cardano.yaci.core.model.governance.VotingProcedure;
import com.bloxbean.cardano.yaci.core.model.governance.VotingProcedures;
import com.bloxbean.cardano.yaci.core.model.governance.actions.InfoAction;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.service.CursorService;
import com.bloxbean.cardano.yaci.store.core.service.publisher.ShelleyBlockEventPublisher;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.governance.domain.CommitteeMember;
import com.bloxbean.cardano.yaci.store.governance.domain.CommitteeMemberDetails;
import com.bloxbean.cardano.yaci.store.governance.domain.DRepStatus;
import com.bloxbean.cardano.yaci.store.governance.storage.CommitteeMemberStorage;
import com.bloxbean.cardano.yaci.store.governance.storage.DRepStorage;
import com.bloxbean.cardano.yaci.store.governance.storage.GovActionProposalStorageReader;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.bloxbean.cardano.yaci.store.governance.jooq.Tables.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A sub-transaction and its parent have the same tx_index and act on the same DRep, committee member or governance
 * action. The sub-transaction's row has the higher index in its transaction, so only ledger_tx_index tells that the
 * parent comes last.
 */
@SpringBootTest
class SubTransactionGovernanceIT {
    private static final int EPOCH = 100;
    private static final long SLOT = 5_000L;
    private static final String COLD_KEY = "cc".repeat(28);
    private static final String DREP = "dd".repeat(28);
    private static final String REWARD_ACCOUNT = "e0" + "aa".repeat(28);
    /** Takes index 0 of the sub-transaction, so its other certificate has a higher index than the parent's. */
    private static final Certificate FILLER = new VoteDelegCert(
            new StakeCredential(StakeCredType.ADDR_KEYHASH, "ff".repeat(28)), Drep.abstain());

    @Autowired
    private ApplicationEventPublisher publisher;
    @Autowired
    private DSLContext dsl;
    @Autowired
    private CommitteeMemberStorage committeeMembers;
    @Autowired
    private DRepStorage dReps;
    @Autowired
    private GovActionProposalStorageReader proposals;

    @BeforeEach
    void setUp() {
        List.of(COMMITTEE_DEREGISTRATION, COMMITTEE_REGISTRATION, COMMITTEE_MEMBER, DREP_REGISTRATION,
                com.bloxbean.cardano.yaci.store.governance.jooq.Tables.DREP, DELEGATION_VOTE, GOV_ACTION_PROPOSAL,
                VOTING_PROCEDURE).forEach(table -> dsl.deleteFrom(table).execute());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void proposalsAndVotesAreStoredWithTheirLedgerPosition(boolean parallel) {
        publish(List.of(
                transaction("X", true, List.of(governance("C0", Vote.YES)), governance("X", Vote.YES)),
                transaction("B", false, List.of(body("C1").build(), governance("C2", Vote.YES)), governance("B", Vote.NO)),
                transaction("D", false, List.of(), governance("D", Vote.ABSTAIN))), parallel);

        assertThat(dsl.selectFrom(GOV_ACTION_PROPOSAL).orderBy(GOV_ACTION_PROPOSAL.LEDGER_TX_INDEX).fetch())
                .extracting(r -> r.getTxHash(), r -> r.getTxIndex(), r -> r.getLedgerTxIndex())
                .containsExactly(tuple("C2", 1, 2), tuple("B", 1, 3), tuple("D", 2, 4));
        assertThat(dsl.selectFrom(VOTING_PROCEDURE).orderBy(VOTING_PROCEDURE.LEDGER_TX_INDEX).fetch())
                .extracting(r -> r.getTxHash(), r -> r.getTxIndex(), r -> r.getLedgerTxIndex(), r -> r.getVote())
                .containsExactly(tuple("C2", 1, 2, "YES"), tuple("B", 1, 3, "NO"), tuple("D", 2, 4, "ABSTAIN"));
    }

    @Test
    void theCertificatesHaveTheirLedgerPosition() {
        publishChildThenParent(List.of(FILLER, registerDRep(), authorizeHotKey("01"), resign()),
                List.of(FILLER, unregisterDRep(), authorizeHotKey("02"), resign()));

        for (var table : List.of(DELEGATION_VOTE, DREP_REGISTRATION, COMMITTEE_REGISTRATION, COMMITTEE_DEREGISTRATION,
                com.bloxbean.cardano.yaci.store.governance.jooq.Tables.DREP)) {
            assertThat(dsl.selectFrom(table).orderBy(table.field("ledger_tx_index")).fetch())
                    .as(table.getName())
                    .extracting(r -> r.get("tx_hash"), r -> r.get("tx_index"), r -> r.get("ledger_tx_index"))
                    .containsExactly(tuple("C", 0, 0), tuple("B", 0, 1));
        }
    }

    @Test
    void aDRepTheParentUnregistersIsRetired() {
        publishChildThenParent(List.of(FILLER, registerDRep()), List.of(unregisterDRep()));

        assertThat(dReps.findDRepsByStatusAndEpoch(DRepStatus.RETIRED, EPOCH)).singleElement().satisfies(dRep -> {
            assertThat(dRep.getTxHash()).isEqualTo("B");
            assertThat(dReps.findRecentDRepRegistration(dRep.getDrepId(), EPOCH).orElseThrow().getStatus())
                    .isEqualTo(DRepStatus.RETIRED);
            // The certificate of the sub-transaction is before the parent's, and nothing is before its own.
            assertThat(dReps.findRecentDRepRegistrationBefore(dRep.getDrepId(), EPOCH, SLOT, 1, 0).orElseThrow().getTxHash())
                    .isEqualTo("C");
            assertThat(dReps.findRecentDRepRegistrationBefore(dRep.getDrepId(), EPOCH, SLOT, 0, 1)).isEmpty();
        });
        assertThat(dReps.findDRepsByStatusAndEpoch(DRepStatus.REGISTERED, EPOCH)).isEmpty();
    }

    @Test
    void aDRepTheParentUpdatesKeepsTheRegistrationOfItsSubTransaction() {
        publishChildThenParent(List.of(FILLER, registerDRep()), List.of(new UpdateDrepCert(credential(DREP), null)));

        assertThat(dReps.findDRepsByStatusAndEpoch(DRepStatus.UPDATED, EPOCH)).singleElement().satisfies(updated -> {
            assertThat(updated.getLedgerTxIndex()).isEqualTo(1);
            var dRep = dReps.findRecentDRepRegistration(updated.getDrepId(), EPOCH).orElseThrow();
            assertThat(dRep.getTxHash()).isEqualTo("B");
            assertThat(dRep.getRegistrationSlot()).isEqualTo(SLOT);
            assertThat(dRep.getDeposit()).isEqualTo(BigInteger.TEN);
        });
    }

    @Test
    void theRegistrationBeforeTheParentsIsThatOfItsSubTransaction() {
        publishChildThenParent(List.of(registerDRep(), unregisterDRep()), List.of(FILLER, registerDRep()));

        assertThat(dReps.findDRepsByStatusAndEpoch(DRepStatus.REGISTERED, EPOCH)).singleElement().satisfies(dRep -> {
            assertThat(dRep.getTxHash()).isEqualTo("B");
            assertThat(dReps.findRecentDRepRegistrationBefore(dRep.getDrepId(), EPOCH, SLOT, 1, 1).orElseThrow().getTxHash())
                    .isEqualTo("C");
        });
    }

    @Test
    void theHotKeyOfACommitteeMemberIsTheParents() {
        saveCommitteeMember();
        publishChildThenParent(List.of(FILLER, authorizeHotKey("01")), List.of(authorizeHotKey("02")));

        assertThat(committeeMembers.getActiveCommitteeMembersDetailsByEpoch(EPOCH))
                .extracting(CommitteeMemberDetails::getHotKey).containsExactly("02".repeat(28));
    }

    @Test
    void aCommitteeMemberTheParentResignsIsNotActive() {
        saveCommitteeMember();
        publishChildThenParent(List.of(FILLER, authorizeHotKey("01")), List.of(resign()));

        assertThat(committeeMembers.getActiveCommitteeMembersDetailsByEpoch(EPOCH)).isEmpty();
    }

    @Test
    void theMostRecentProposalIsTheParents() {
        var child = body("C").proposalProcedures(List.of(proposal(), proposal())).build();
        var parent = body("B").proposalProcedures(List.of(proposal())).build();
        publish(List.of(transaction("B", false, List.of(child), parent)), false);

        // Store the sub-transaction's rows last, so that the insertion order cannot give the right answer.
        var childRows = dsl.selectFrom(GOV_ACTION_PROPOSAL).where(GOV_ACTION_PROPOSAL.TX_HASH.eq("C")).fetch();
        assertThat(childRows).hasSize(2);
        dsl.deleteFrom(GOV_ACTION_PROPOSAL).where(GOV_ACTION_PROPOSAL.TX_HASH.eq("C")).execute();
        childRows.forEach(row -> {
            row.changed(true);
            dsl.executeInsert(row);
        });

        assertThat(proposals.findMostRecentGovActionByType(GovActionType.INFO_ACTION).orElseThrow().getTxHash())
                .isEqualTo("B");
    }

    private void saveCommitteeMember() {
        committeeMembers.saveAll(List.of(CommitteeMember.builder().hash(COLD_KEY).slot(100L)
                .credType(CredentialType.ADDR_KEYHASH).startEpoch(1).expiredEpoch(EPOCH + 10).epoch(1).build()));
    }

    private void publishChildThenParent(List<Certificate> child, List<Certificate> parent) {
        publish(List.of(transaction("B", false, List.of(body("C").certificates(child).build()),
                body("B").certificates(parent).build())), false);
    }

    private void publish(List<Transaction> transactions, boolean parallel) {
        Block block = mock(Block.class);
        when(block.getHeader()).thenReturn(mock(BlockHeader.class));
        var metadata = EventMetadata.builder().era(Era.Conway).epochNumber(EPOCH).slot(SLOT).block(SLOT)
                .blockHash("block-" + SLOT).build();
        try (ExecutorService blocks = Executors.newSingleThreadExecutor(); ExecutorService events = Executors.newFixedThreadPool(3)) {
            var blockPublisher = new ShelleyBlockEventPublisher(blocks, events, publisher, mock(CursorService.class),
                    StoreProperties.builder().blocksBatchSize(100).blocksPartitionSize(15).processingThreadsTimeout(1).build());
            if (parallel) {
                blockPublisher.publishBlockEventsInParallel(metadata, block, transactions);
                blockPublisher.processBlocksInParallel();
            } else {
                blockPublisher.publishBlockEvents(metadata, block, transactions);
            }
        }
    }

    private static Transaction transaction(String txHash, boolean invalid, List<TransactionBody> children, TransactionBody body) {
        var subTransactions = children.stream()
                .map(child -> SubTransaction.builder().body(child).witnesses(new Witnesses()).build()).toList();
        return Transaction.builder().txHash(txHash).invalid(invalid).witnesses(new Witnesses())
                .body(body.toBuilder().subTransactions(subTransactions).build()).build();
    }

    private static TransactionBody governance(String txHash, Vote vote) {
        Map<GovActionId, VotingProcedure> votes = Map.of(new GovActionId("action", 0), new VotingProcedure(vote, null));
        Map<Voter, Map<GovActionId, VotingProcedure>> voting = new LinkedHashMap<>();
        voting.put(new Voter(VoterType.DREP_KEY_HASH, DREP), votes);
        return body(txHash).proposalProcedures(List.of(proposal())).votingProcedures(new VotingProcedures(voting)).build();
    }

    private static TransactionBody.TransactionBodyBuilder body(String txHash) {
        return TransactionBody.builder().txHash(txHash).inputs(Set.of()).outputs(List.of());
    }

    private static ProposalProcedure proposal() {
        return new ProposalProcedure(BigInteger.TEN, REWARD_ACCOUNT, new InfoAction(), null);
    }

    private static Certificate registerDRep() {
        return new RegDrepCert(credential(DREP), BigInteger.TEN, null);
    }

    private static Certificate unregisterDRep() {
        return new UnregDrepCert(credential(DREP), BigInteger.TEN);
    }

    private static Certificate authorizeHotKey(String hexByte) {
        return new AuthCommitteeHotCert(credential(COLD_KEY), credential(hexByte.repeat(28)));
    }

    private static Certificate resign() {
        return new ResignCommitteeColdCert(credential(COLD_KEY), null);
    }

    private static Credential credential(String hash) {
        return new Credential(StakeCredType.ADDR_KEYHASH, hash);
    }
}
