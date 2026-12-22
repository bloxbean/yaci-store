package com.bloxbean.cardano.yaci.store.utxo.storage.impl;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.serializers.TransactionBodySerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Query examples for the certificate ordering and treasury accounting in ADR 0013. */
class NestedLedgerEffectsTest {
    private Connection connection;
    private JdbcTemplate db;

    @BeforeEach
    void openReviewTables() throws Exception {
        String url = System.getenv("YACI_NESTED_TEST_JDBC_URL");
        connection = DriverManager.getConnection(url != null ? url :
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        connection.setAutoCommit(false);
        db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        if (url != null) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            db.execute("create temporary table review_session (id integer)");
            db.execute("set local search_path to pg_temp");
            assertThat(db.queryForObject("select current_schema()", String.class)).startsWith("pg_temp_");
        }
        ScriptUtils.executeSqlScript(connection, new FileSystemResource(
                "../transaction/src/main/resources/db/store/postgresql/V0_300_1__init.sql"));
        ScriptUtils.executeSqlScript(connection, new FileSystemResource(
                "../staking/src/main/resources/db/store/postgresql/V0_800_1__init.sql"));
        ScriptUtils.executeSqlScript(connection, new ClassPathResource("nested-transaction/transaction_child.sql"));
        ScriptUtils.executeSqlScript(connection, new ClassPathResource("nested-transaction/ledger-effects.sql"));
    }

    @AfterEach
    void closeReviewTables() throws Exception {
        if (connection != null) {
            try (Connection opened = connection) {
                opened.rollback();
            }
        }
    }

    @Test
    void latestDelegationFollowsBlockOrderThenBodyOrderThenCertificateIndex() {
        // Synthetic certificates for one stake address. Certificate indexes restart in every body.
        delegate("standalone", 30, 4, null, 8, "old-pool");
        delegate("child-zero", 31, 0, 0, 6, "first-pool");
        delegate("child-one", 31, 0, 1, 0, "second-pool");
        delegate("child-one", 31, 0, 1, 1, "third-pool");
        assertThat(latestPool()).isEqualTo("third-pool");

        delegate("parent", 31, 0, null, 0, "parent-pool");
        assertThat(db.queryForObject("""
                select pool_id from delegation where address = 'stake-test'
                order by slot desc, tx_index desc, cert_index desc limit 1
                """, String.class)).isEqualTo("first-pool");
        assertThat(latestPool()).isEqualTo("parent-pool");

        delegate("next-top-level", 31, 1, null, 0, "next-pool");
        assertThat(latestPool()).isEqualTo("next-pool");
        db.update("delete from delegation where slot > 30");
        assertThat(latestPool()).isEqualTo("old-pool");
    }

    private void delegate(String hash, long slot, int txIndex, Integer childIndex, int certIndex, String pool) {
        db.update("""
                insert into delegation (tx_hash, slot, tx_index, sub_tx_index, cert_index, credential, address, pool_id)
                values (?, ?, ?, ?, ?, 'credential', 'stake-test', ?)
                """, hash, slot, txIndex, childIndex, certIndex, pool);
    }

    private String latestPool() {
        return db.queryForObject("select pool_id from review_latest_delegation where address = 'stake-test'", String.class);
    }

    @Test
    void eachValidBodyContributesItsOwnDonationOnceAcrossRollbackAndReplay() throws Exception {
        String hex = new ClassPathResource("nested-transaction/ledger-golden-tx.hex")
                .getContentAsString(StandardCharsets.US_ASCII).strip();
        byte[] bodyBytes = CborSpan.of(HexUtil.decodeHexString(hex)).get(0).bytes();
        var parent = TransactionBodySerializer.INSTANCE.read(bodyBytes, Era.Dijkstra);
        assertThat(parent.getTxHash()).isEqualTo("07c5071e17b0c34ac0402f4a18a7c4a1acf897e6b1e8aeb5e8d279994a05a164");
        var oneAda = BigInteger.valueOf(1_000_000L);
        assertThat(parent.getDonation()).isEqualTo(oneAda);
        assertThat(parent.getSubTransactions()).singleElement().satisfies(child ->
                assertThat(child.getBody().getDonation()).isEqualTo(oneAda));

        db.update("insert into transaction (tx_hash, slot, epoch, treasury_donation) values ('standalone', 30, 7, 5000000)");
        recordDonations(parent, true);
        assertThat(db.queryForObject("select sum(treasury_donation) from transaction where epoch = 8", Long.class))
                .isEqualTo(1_000_000L);
        assertThat(epochDonation(8)).isEqualTo(2_000_000L);
        recordDonations(parent, true);
        assertThat(epochDonation(8)).isEqualTo(2_000_000L);

        db.update("delete from transaction where slot > 30");
        assertThat(epochDonation(8)).isNull();
        assertThat(db.queryForObject("select count(*) from transaction_child", Integer.class)).isZero();
        assertThat(epochDonation(7)).isEqualTo(5_000_000L);
        recordDonations(parent, false);
        assertThat(db.queryForObject("select count(*) from transaction where invalid is true", Integer.class)).isOne();
        assertThat(epochDonation(8)).isNull();
        db.update("delete from transaction where slot > 30");

        recordDonations(parent, true);
        assertThat(epochDonation(8)).isEqualTo(2_000_000L);
        assertThat(epochDonation(7)).isEqualTo(5_000_000L);
    }

    private void recordDonations(TransactionBody body, boolean valid) {
        int inserted = db.update("""
                insert into transaction (tx_hash, slot, epoch, invalid, treasury_donation)
                values (?, 31, 8, ?, ?) on conflict do nothing
                """, body.getTxHash(), !valid, body.getDonation());
        if (inserted == 0 || !valid) {
            return;
        }
        var children = body.getSubTransactions();
        for (int index = 0; index < children.size(); index++) {
            var child = children.get(index).getBody();
            db.update("""
                    insert into transaction_child (parent_tx_hash, child_index, child_tx_hash, treasury_donation)
                    values (?, ?, ?, ?)
                    """, body.getTxHash(), index, child.getTxHash(), child.getDonation());
        }
    }

    private Long epochDonation(int epoch) {
        return db.queryForObject("select (select total from review_donation_by_epoch where epoch = ?)", Long.class, epoch);
    }
}
