package com.bloxbean.cardano.yaci.store.blockfrost.account.storage.impl;

import com.bloxbean.cardano.yaci.store.blockfrost.account.storage.impl.model.AccountDelegation;
import com.bloxbean.cardano.yaci.store.blockfrost.account.storage.impl.model.AccountRegistration;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.utxo.UtxoStoreProperties;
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
class BFAccountSubTransactionTest {
    private static final String STAKE_ADDRESS = "stake_test1upyxd0pgmepw5je3s7tekv0puwx33au8nsaq6y08f9yptecct8flv";
    private static final int EPOCH = 100;
    private static final long SLOT = 5_000L;

    private JdbcTemplate jdbc;
    private BFAccountStorageReaderImpl reader;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/store/h2").outOfOrder(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        var dsl = DSL.using(dataSource, SQLDialect.H2, new Settings().withRenderQuotedNames(RenderQuotedNames.NEVER));
        reader = new BFAccountStorageReaderImpl(dsl, new UtxoStoreProperties());
    }

    @Test
    void theAccountHasTheDelegationsOfTheParent() {
        registration("child", 0, 0, "STAKE_REGISTRATION");
        insert("delegation", "child", 0, 1, Map.of("address", STAKE_ADDRESS, "credential", "cred", "pool_id", "pool1"));
        insert("delegation", "parent", 1, 0, Map.of("address", STAKE_ADDRESS, "credential", "cred", "pool_id", "pool2"));
        insert("delegation_vote", "child", 0, 2, Map.of("address", STAKE_ADDRESS, "drep_type", "ABSTAIN"));
        insert("delegation_vote", "parent", 1, 1, Map.of("address", STAKE_ADDRESS, "drep_type", "NO_CONFIDENCE"));

        var account = reader.getAccountInfo(STAKE_ADDRESS).orElseThrow();
        assertThat(account.poolId()).isEqualTo("pool2");
        assertThat(account.drepId()).isEqualTo("drep_always_no_confidence");
        assertThat(reader.findDelegations(STAKE_ADDRESS, 0, 10, Order.asc)).extracting(AccountDelegation::txHash)
                .containsExactly("child", "parent");
        assertThat(reader.findDelegations(STAKE_ADDRESS, 0, 10, Order.desc)).extracting(AccountDelegation::txHash)
                .containsExactly("parent", "child");
    }

    @Test
    void theParentDelegatesTheAccountItsSubTransactionRegistered() {
        registration("child", 0, 1, "STAKE_REGISTRATION");
        insert("delegation", "parent", 1, 0, Map.of("address", STAKE_ADDRESS, "credential", "cred", "pool_id", "pool1"));
        insert("delegation_vote", "parent", 1, 0, Map.of("address", STAKE_ADDRESS, "drep_type", "ABSTAIN"));

        var account = reader.getAccountInfo(STAKE_ADDRESS).orElseThrow();
        assertThat(account.poolId()).isEqualTo("pool1");
        assertThat(account.drepId()).isEqualTo("drep_always_abstain");
    }

    @Test
    void theAccountIsNotRegisteredWhenTheParentDeregistersIt() {
        registration("child", 0, 1, "STAKE_REGISTRATION");
        registration("parent", 1, 0, "STAKE_DEREGISTRATION");

        assertThat(reader.getAccountInfo(STAKE_ADDRESS).orElseThrow().registered()).isFalse();
        assertThat(reader.findRegistrations(STAKE_ADDRESS, 0, 10, Order.asc)).extracting(AccountRegistration::txHash)
                .containsExactly("child", "parent");
        assertThat(reader.findRegistrations(STAKE_ADDRESS, 0, 10, Order.desc)).extracting(AccountRegistration::txHash)
                .containsExactly("parent", "child");
    }

    private void registration(String txHash, int ledgerTxIndex, int certIndex, String type) {
        insert("stake_registration", txHash, ledgerTxIndex, certIndex, Map.of("address", STAKE_ADDRESS, "credential", "cred", "type", type));
    }

    private void insert(String table, String txHash, int ledgerTxIndex, int index, Map<String, Object> columns) {
        var row = new HashMap<>(columns);
        row.putAll(Map.of("tx_hash", txHash, "tx_index", 0, "ledger_tx_index", ledgerTxIndex, "slot", SLOT, "epoch", EPOCH));
        row.put(table.equals("voting_procedure") ? "idx" : "cert_index", index);
        new SimpleJdbcInsert(jdbc).withTableName(table).usingColumns(row.keySet().toArray(String[]::new)).execute(row);
    }
}
