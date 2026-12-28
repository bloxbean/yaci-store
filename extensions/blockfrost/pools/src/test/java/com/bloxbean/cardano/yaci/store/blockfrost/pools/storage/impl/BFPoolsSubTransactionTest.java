package com.bloxbean.cardano.yaci.store.blockfrost.pools.storage.impl;

import com.bloxbean.cardano.yaci.store.blockfrost.pools.dto.BFPoolDelegatorDto;
import com.bloxbean.cardano.yaci.store.blockfrost.pools.storage.impl.model.BFPoolRegistrationInfo;
import com.bloxbean.cardano.yaci.store.blockfrost.pools.storage.impl.model.BFPoolUpdate;
import com.bloxbean.cardano.yaci.store.blockfrost.pools.storage.impl.model.BFPoolVote;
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
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A sub-transaction ("child", ledger position 0) and its parent (position 1) have the same slot and tx_index. The
 * sub-transaction's row has the higher index in its transaction, so only ledger_tx_index tells that the parent comes last.
 */
class BFPoolsSubTransactionTest {
    private static final String POOL = "aa".repeat(28);
    private static final String OTHER_POOL = "bb".repeat(28);
    private static final int EPOCH = 100;
    private static final long SLOT = 5_000L;

    private JdbcTemplate jdbc;
    private BFPoolsStorageReaderImpl reader;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/store/h2").outOfOrder(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        var dsl = DSL.using(dataSource, SQLDialect.H2, new Settings().withRenderQuotedNames(RenderQuotedNames.NEVER));
        reader = new BFPoolsStorageReaderImpl(dsl, new ObjectMapper());
    }

    @Test
    void thePoolHasTheParametersOfTheParent() {
        poolRegistration("child", 0, 1, "REGISTRATION", "vrf1", "url1");
        poolRegistration("parent", 1, 0, "UPDATE", "vrf2", "url2");

        var pool = reader.getPoolDetail(POOL).orElseThrow();
        assertThat(pool.vrfKey()).isEqualTo("vrf2");
        assertThat(pool.registration()).containsExactly("child", "parent");
        assertThat(reader.getVrfKeyByPoolId(POOL)).contains("vrf2");
        assertThat(reader.getPoolMetadata(POOL).orElseThrow().metadataUrl()).isEqualTo("url2");
        assertThat(reader.getPoolRelays(POOL)).singleElement().satisfies(relay -> assertThat(relay.getDns()).isEqualTo("vrf2.example"));
        assertThat(reader.getLatestPoolStatus(POOL)).contains("UPDATE");
        assertThat(reader.getExtendedPools(0, 10, "asc")).extracting(BFPoolRegistrationInfo::vrfKey).containsExactly("vrf2");
    }

    @Test
    void theFeesOfThePoolAreThoseOfTheParent() {
        poolRegistration("child", 0, 1, "REGISTRATION", "vrf1", "url1");
        poolRegistration("parent", 1, 0, "UPDATE", "vrf2", "url2");
        jdbc.update("update pool set active_epoch = 102");
        jdbc.update("update pool_registration set margin_numerator = 0, margin_denominator = 1, cost = case tx_hash when 'child' then 10 else 20 end");
        jdbc.update("insert into epoch_stake(epoch, address, amount, pool_id) values (100, 'stake1', 7, ?)", POOL);
        jdbc.update("insert into reward(address, earned_epoch, type, pool_id, amount, spendable_epoch, slot) values ('stake1', 102, 'leader', ?, 100, 104, 1)", POOL);

        assertThat(reader.getPoolHistoryFull(POOL, 0, 10, "asc")).singleElement()
                .satisfies(history -> assertThat(history.getFees()).isEqualTo("20"));
    }

    @Test
    void thePoolIsRetiringWhenTheParentRetiresIt() {
        poolRegistration("child", 0, 1, "REGISTRATION", "vrf1", "url1");
        insert("pool", "parent", 1, 0, Map.of("pool_id", POOL, "status", "RETIRING", "retire_epoch", 110, "registration_slot", SLOT));
        insert("pool_retirement", "parent", 1, 0, Map.of("pool_id", POOL, "retirement_epoch", 110));

        assertThat(reader.getPoolIds(0, 10, "asc")).isEmpty();
        assertThat(reader.getRetiringPools(0, 10, "asc")).hasSize(1);
        assertThat(reader.getPoolUpdates(POOL, 0, 10, "asc")).extracting(BFPoolUpdate::action).containsExactly("registered", "deregistered");
        assertThat(reader.getPoolUpdates(POOL, 0, 10, "desc")).extracting(BFPoolUpdate::action).containsExactly("deregistered", "registered");
    }

    @Test
    void theRetirementsAreInLedgerOrder() {
        poolRegistration("earlier", 0, 0, "REGISTRATION", "vrf1", "url1");
        // Inserted in reverse, and "a-parent" sorts before "child".
        insert("pool_retirement", "a-parent", 2, 0, Map.of("pool_id", POOL, "retirement_epoch", 111));
        insert("pool_retirement", "child", 1, 1, Map.of("pool_id", POOL, "retirement_epoch", 110));

        assertThat(reader.getPoolDetail(POOL).orElseThrow().retirement()).containsExactly("child", "a-parent");
    }

    @Test
    void theDelegatorBelongsToThePoolTheParentDelegatedTo() {
        insert("delegation", "child", 0, 1, Map.of("address", "stake1", "credential", "cred", "pool_id", OTHER_POOL));
        insert("delegation", "parent", 1, 0, Map.of("address", "stake1", "credential", "cred", "pool_id", POOL));
        jdbc.update("insert into adapot_jobs(epoch, slot, type, status) values (101, 6000, 'REWARD_CALC', 'COMPLETED')");
        jdbc.update("insert into epoch_stake(epoch, address, amount, pool_id) values (100, 'stake1', 7, ?), (99, 'stake1', 7, ?)", POOL, OTHER_POOL);

        assertThat(reader.getPoolDelegatorsBase(POOL, 0, 10, "asc")).extracting(BFPoolDelegatorDto::getAddress).containsExactly("stake1");
        assertThat(reader.getPoolDelegatorsBase(OTHER_POOL, 0, 10, "asc")).isEmpty();
        assertThat(reader.getPoolDelegatorsFull(POOL, 0, 10, "asc")).extracting(BFPoolDelegatorDto::getAddress).containsExactly("stake1");
        assertThat(reader.getPoolDelegatorsFull(OTHER_POOL, 0, 10, "asc")).isEmpty();
    }

    @Test
    void theVotesAreInLedgerOrder() {
        vote("child", 0, 1, "NO");
        vote("parent", 1, 0, "YES");

        assertThat(reader.getPoolVotes(POOL, 0, 10, "asc")).extracting(BFPoolVote::txHash).containsExactly("child", "parent");
        assertThat(reader.getPoolVotes(POOL, 0, 10, "desc")).extracting(BFPoolVote::txHash).containsExactly("parent", "child");
    }

    private void vote(String txHash, int ledgerTxIndex, int index, String vote) {
        insert("voting_procedure", txHash, ledgerTxIndex, index, Map.of("id", UUID.randomUUID(), "voter_type", "STAKING_POOL_KEY_HASH",
                "voter_hash", POOL, "gov_action_tx_hash", "action", "gov_action_index", 0, "vote", vote));
    }

    private void poolRegistration(String txHash, int ledgerTxIndex, int certIndex, String status, String vrfKey, String url) {
        insert("pool_registration", txHash, ledgerTxIndex, certIndex, Map.of("pool_id", POOL, "vrf_key", vrfKey, "metadata_url", url,
                "relays", ("[{\"port\":3001,\"dnsName\":\"" + vrfKey + ".example\"}]").getBytes()));
        insert("pool", txHash, ledgerTxIndex, certIndex, Map.of("pool_id", POOL, "status", status, "registration_slot", SLOT));
    }

    private void insert(String table, String txHash, int ledgerTxIndex, int index, Map<String, Object> columns) {
        var row = new HashMap<>(columns);
        row.putAll(Map.of("tx_hash", txHash, "tx_index", 0, "ledger_tx_index", ledgerTxIndex, "slot", SLOT, "epoch", EPOCH));
        row.put(table.equals("voting_procedure") ? "idx" : "cert_index", index);
        new SimpleJdbcInsert(jdbc).withTableName(table).usingColumns(row.keySet().toArray(String[]::new)).execute(row);
    }
}
