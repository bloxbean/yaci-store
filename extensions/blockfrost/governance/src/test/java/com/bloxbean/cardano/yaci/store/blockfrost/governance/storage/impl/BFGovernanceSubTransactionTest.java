package com.bloxbean.cardano.yaci.store.blockfrost.governance.storage.impl;

import com.bloxbean.cardano.client.governance.GovId;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.store.blockfrost.governance.storage.impl.model.BFDRep;
import com.bloxbean.cardano.yaci.store.blockfrost.governance.storage.impl.model.BFDRepDelegator;
import com.bloxbean.cardano.yaci.store.blockfrost.governance.storage.impl.model.BFProposal;
import com.bloxbean.cardano.yaci.store.blockfrost.governance.util.BFDRepIdentity;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.governance.domain.DRepRegistration;
import com.bloxbean.cardano.yaci.store.governance.domain.VotingProcedure;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.conf.RenderQuotedNames;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A sub-transaction ("child", ledger position 0) and its parent (position 1) have the same slot and tx_index. The
 * sub-transaction's row has the higher index in its transaction, so only ledger_tx_index tells that the parent comes last.
 */
class BFGovernanceSubTransactionTest {
    private static final String DREP = "dd".repeat(28);
    private static final String OTHER_DREP = "ee".repeat(28);
    private static final String REG = "REG_DREP_CERT";
    private static final String UNREG = "UNREG_DREP_CERT";
    private static final String UPDATE = "UPDATE_DREP_CERT";
    private static final int EPOCH = 100;
    private static final long SLOT = 5_000L;

    private JdbcTemplate jdbc;
    private BFGovernanceStorageReaderImpl reader;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/store/h2").outOfOrder(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        var dsl = DSL.using(dataSource, SQLDialect.H2, new Settings().withRenderQuotedNames(RenderQuotedNames.NEVER));
        reader = new BFGovernanceStorageReaderImpl(dsl, new ObjectMapper());
    }

    @Test
    void theDRepIsRetiredWhenTheParentUnregistersIt() {
        dRep("child", 0, 1, DREP, REG, "REGISTERED", "url1");
        dRep("parent", 1, 0, DREP, UNREG, "RETIRED", null);

        assertThat(reader.findDRepById(identity(DREP)).orElseThrow().getStatus()).isEqualTo("RETIRED");
        assertThat(reader.findAllDReps(0, 10, Order.asc)).extracting(BFDRep::getStatus).containsExactly("RETIRED");
    }

    @Test
    void theDRepHasTheAnchorOfTheParent() {
        dRep("child", 0, 1, DREP, REG, "REGISTERED", "url1");
        dRep("parent", 1, 0, DREP, UPDATE, "UPDATED", "url2");

        assertThat(reader.findDRepMetadata(identity(DREP)).orElseThrow().getAnchorUrl()).isEqualTo("url2");
        assertThat(reader.findAllDReps(0, 10, Order.asc)).extracting(BFDRep::getAnchorUrl).containsExactly("url2");
        assertThat(reader.findDRepUpdates(identity(DREP), 0, 10, Order.asc)).extracting(DRepRegistration::getTxHash)
                .containsExactly("child", "parent");
        assertThat(reader.findDRepUpdates(identity(DREP), 0, 10, Order.desc)).extracting(DRepRegistration::getTxHash)
                .containsExactly("parent", "child");
    }

    @Test
    void theDRepsAreInTheOrderOfTheirFirstRegistration() {
        dRep("child", 0, 1, OTHER_DREP, REG, "REGISTERED", "url1");
        dRep("parent", 1, 0, DREP, REG, "REGISTERED", "url2");
        delegation("sibling", 2, 0, "stake1", null, "ABSTAIN");

        assertThat(reader.findAllDReps(0, 10, Order.asc)).extracting(BFDRep::getDrepId)
                .containsExactly(id(OTHER_DREP), id(DREP), "drep_always_abstain");
        assertThat(reader.findAllDReps(0, 10, Order.desc)).extracting(BFDRep::getDrepId)
                .containsExactly("drep_always_abstain", id(DREP), id(OTHER_DREP));
    }

    @Test
    void theUnregisteredDRepsAreInTheOrderOfTheirFirstDelegation() {
        delegation("child", 0, 1, "stake1", OTHER_DREP, "ADDR_KEYHASH");
        delegation("parent", 1, 0, "stake1", DREP, "ADDR_KEYHASH");

        assertThat(reader.findAllDReps(0, 10, Order.asc)).extracting(BFDRep::getDrepId).containsExactly(id(OTHER_DREP), id(DREP));
    }

    @Test
    void theDelegatorBelongsToTheDRepTheParentDelegatedTo() {
        stakeRegistration("earlier", 0, 0, "STAKE_REGISTRATION");
        dRep("earlier", 0, 1, DREP, REG, "REGISTERED", "url1");
        dRep("earlier", 0, 2, OTHER_DREP, REG, "REGISTERED", "url1");
        delegation("child", 1, 4, "stake1", OTHER_DREP, "ADDR_KEYHASH");
        delegation("parent", 2, 3, "stake1", DREP, "ADDR_KEYHASH");

        assertThat(delegators(DREP)).containsExactly("stake1");
        assertThat(delegators(OTHER_DREP)).isEmpty();
    }

    @Test
    void theDelegatorsAreInTheOrderOfTheirDelegation() {
        stakeRegistration("earlier", 0, 0, "STAKE_REGISTRATION");
        insert("stake_registration", "earlier", 0, 1, Map.of("address", "stake2", "credential", "cred", "type", "STAKE_REGISTRATION"));
        dRep("earlier", 0, 2, DREP, REG, "REGISTERED", "url1");
        delegation("child", 1, 4, "stake2", DREP, "ADDR_KEYHASH");
        delegation("parent", 2, 3, "stake1", DREP, "ADDR_KEYHASH");

        assertThat(delegators(DREP)).containsExactly("stake2", "stake1");
        assertThat(reader.findDRepDelegators(identity(DREP), 0, 1, Order.asc)).extracting(BFDRepDelegator::getAddress)
                .containsExactly("stake2");
    }

    @Test
    void theParentDelegatesToTheDRepItsSubTransactionRegistered() {
        stakeRegistration("child", 0, 1, "STAKE_REGISTRATION");
        dRep("child", 0, 2, DREP, REG, "REGISTERED", "url1");
        delegation("parent", 1, 0, "stake1", DREP, "ADDR_KEYHASH");

        assertThat(delegators(DREP)).containsExactly("stake1");
    }

    @Test
    void theDRepHasNoDelegatorWhenTheParentUnregistersTheAccountOrTheDRep() {
        stakeRegistration("child", 0, 1, "STAKE_REGISTRATION");
        dRep("child", 0, 2, DREP, REG, "REGISTERED", "url1");
        delegation("child", 0, 3, "stake1", DREP, "ADDR_KEYHASH");
        assertThat(delegators(DREP)).containsExactly("stake1");

        stakeRegistration("parent", 1, 0, "STAKE_DEREGISTRATION");
        assertThat(delegators(DREP)).isEmpty();

        jdbc.update("delete from stake_registration where tx_hash = 'parent'");
        dRep("parent", 1, 0, DREP, UNREG, "RETIRED", null);
        assertThat(delegators(DREP)).isEmpty();
    }

    @Test
    void theVotesAreInLedgerOrder() {
        vote("child", 0, 1, "NO");
        vote("parent", 1, 0, "YES");

        assertThat(reader.findDRepVotes(identity(DREP), 0, 10, Order.asc)).extracting(VotingProcedure::getTxHash)
                .containsExactly("child", "parent");
        assertThat(reader.findDRepVotes(identity(DREP), 0, 10, Order.desc)).extracting(VotingProcedure::getTxHash)
                .containsExactly("parent", "child");
        assertThat(reader.findProposalVotes("action", 0, 0, 10, Order.asc)).extracting(VotingProcedure::getTxHash)
                .containsExactly("child", "parent");
        assertThat(reader.findProposalVotes("action", 0, 0, 10, Order.desc)).extracting(VotingProcedure::getTxHash)
                .containsExactly("parent", "child");
    }

    @Test
    void theProposalsAreInLedgerOrder() {
        proposal("child", 0, 1);
        proposal("parent", 1, 0);

        assertThat(reader.findAllProposals(0, 10, Order.asc)).extracting(BFProposal::getTxHash).containsExactly("child", "parent");
        assertThat(reader.findAllProposals(0, 10, Order.desc)).extracting(BFProposal::getTxHash).containsExactly("parent", "child");
    }

    private void proposal(String txHash, int ledgerTxIndex, int index) {
        insert("gov_action_proposal", txHash, ledgerTxIndex, index, Map.of("type", "INFO_ACTION", "deposit", 10));
    }

    private List<String> delegators(String dRepHash) {
        return reader.findDRepDelegators(identity(dRepHash), 0, 10, Order.asc).stream().map(BFDRepDelegator::getAddress).toList();
    }

    private static String id(String dRepHash) {
        return GovId.drepFromKeyHash(HexUtil.decodeHexString(dRepHash));
    }

    private static BFDRepIdentity identity(String dRepHash) {
        return BFDRepIdentity.parse(id(dRepHash));
    }

    private void vote(String txHash, int ledgerTxIndex, int index, String vote) {
        insert("voting_procedure", txHash, ledgerTxIndex, index, Map.of("id", UUID.randomUUID(), "voter_type", "DREP_KEY_HASH",
                "voter_hash", DREP, "gov_action_tx_hash", "action", "gov_action_index", 0, "vote", vote));
    }

    private void stakeRegistration(String txHash, int ledgerTxIndex, int certIndex, String type) {
        insert("stake_registration", txHash, ledgerTxIndex, certIndex, Map.of("address", "stake1", "credential", "cred", "type", type));
    }

    private void delegation(String txHash, int ledgerTxIndex, int certIndex, String address, String dRepHash, String type) {
        var columns = new HashMap<String, Object>(Map.of("address", address, "drep_type", type));
        if (dRepHash != null) {
            columns.putAll(Map.of("drep_hash", dRepHash, "drep_id", id(dRepHash)));
        }
        insert("delegation_vote", txHash, ledgerTxIndex, certIndex, columns);
    }

    private void dRep(String txHash, int ledgerTxIndex, int certIndex, String dRepHash, String type, String status, String url) {
        insert("drep", txHash, ledgerTxIndex, certIndex, Map.of("drep_id", id(dRepHash), "drep_hash", dRepHash, "status", status,
                "registration_slot", SLOT));
        var columns = new HashMap<String, Object>(Map.of("drep_id", id(dRepHash), "drep_hash", dRepHash, "type", type,
                "cred_type", "ADDR_KEYHASH"));
        columns.put("anchor_url", url);
        insert("drep_registration", txHash, ledgerTxIndex, certIndex, columns);
    }

    private void insert(String table, String txHash, int ledgerTxIndex, int index, Map<String, Object> columns) {
        var row = new HashMap<>(columns);
        row.putAll(Map.of("tx_hash", txHash, "tx_index", 0, "ledger_tx_index", ledgerTxIndex, "slot", SLOT, "epoch", EPOCH));
        row.put(table.equals("voting_procedure") || table.equals("gov_action_proposal") ? "idx" : "cert_index", index);
        new SimpleJdbcInsert(jdbc).withTableName(table).usingColumns(row.keySet().toArray(String[]::new)).execute(row);
    }
}
