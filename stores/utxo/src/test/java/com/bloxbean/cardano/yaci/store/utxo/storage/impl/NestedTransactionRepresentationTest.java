package com.bloxbean.cardano.yaci.store.utxo.storage.impl;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.model.Amount;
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
import static org.assertj.core.api.Assertions.tuple;

/** Executable example for ADR 0013, using Store's transaction and address_utxo schemas. */
class NestedTransactionRepresentationTest {
    private static final String PARENT = "dac250a5629c8b6f5d76349588ae5b7fd1762ca6523057748d5aa14762682b94";
    private static final String CHILD = "5d76e2e95326df264b9772a1b097957f8eb6a18e7333ab446bac8bb7bfdb92cb";
    private static final long SLOT = 1_338_003L;
    private Connection connection;
    private JdbcTemplate db;

    @BeforeEach
    void openReviewTables() throws Exception {
        String url = System.getenv("YACI_NESTED_TEST_JDBC_URL");
        boolean postgres = url != null;
        connection = DriverManager.getConnection(postgres ? url :
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        connection.setAutoCommit(false);
        db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        if (postgres) {
            // All unqualified names in the init scripts must resolve only in this session's temp schema.
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            db.execute("create temporary table nested_review_session (id integer)");
            db.execute("set local search_path to pg_temp");
            assertThat(db.queryForObject("select current_schema()", String.class)).startsWith("pg_temp_");
        }
        ScriptUtils.executeSqlScript(connection, new FileSystemResource(
                "../transaction/src/main/resources/db/store/postgresql/V0_300_1__init.sql"));
        runScript("db/store/postgresql/V0_200_1__init.sql");
        runScript("nested-transaction/transaction_child.sql");
    }

    private void runScript(String resource) {
        ScriptUtils.executeSqlScript(connection, new ClassPathResource(resource));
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
    void childOwnsThePaymentAndSharesTheParentsRollbackBoundary() throws Exception {
        var parent = fixture("musashi-59625");
        assertThat(parent.getTxHash()).isEqualTo(PARENT);
        assertThat(parent.getSubTransactions()).extracting(sub -> sub.getBody().getTxHash()).containsExactly(CHILD);
        var payment = parent.getSubTransactions().get(0).getBody().getOutputs().get(0);
        assertThat(payment.getAddress()).isEqualTo("addr_test1qqz687wgyptmg87zdh3a9m86056det7tutlvjh6kjk79zruyfg6xfxf6"
                + "kc97cyg4zx36uh9wv3x3g3e98plume75euvq02f2zu");
        var policy = "1fd0190f1816f66a28208ce5836f64f54d99bdc2a088fee8e14547ed.";
        assertThat(payment.getAmounts()).extracting(Amount::getUnit, Amount::getQuantity)
                .containsExactlyInAnyOrder(tuple("lovelace", BigInteger.valueOf(74_000_000)),
                        tuple(policy + "63617264616e6f2d632d76342d737562", BigInteger.ONE),
                        tuple(policy + "6c6163652d76342d737562", BigInteger.ONE));

        adopt(parent, true, SLOT);
        assertPayment(payment.getAddress());
        adopt(parent, true, SLOT);
        assertPayment(payment.getAddress());

        db.update("delete from address_utxo where slot > ?", SLOT - 1);
        db.update("delete from transaction where slot > ?", SLOT - 1);
        assertThat(count("select count(*) from transaction")).isZero();
        assertThat(count("select count(*) from transaction_child")).isZero();
        assertThat(count("select count(*) from address_utxo")).isZero();

        adopt(parent, true, SLOT);
        assertPayment(payment.getAddress());
    }

    @Test
    void phaseTwoFailureDoesNotApplyTheChild() throws Exception {
        adopt(fixture("musashi-59625"), false, SLOT);
        assertThat(count("select count(*) from transaction where invalid = true")).isOne();
        assertThat(count("select count(*) from transaction_child")).isZero();
        assertThat(db.queryForList("select output_index from address_utxo where tx_hash = ?", Integer.class, CHILD)).isEmpty();
    }

    @Test
    void twoChildrenKeepTheirEncodedOrderUnderOneParent() throws Exception {
        var parent = fixture("two-children");
        adopt(parent, true, 1L);
        var hashes = db.queryForList("select child_tx_hash from transaction_child where parent_tx_hash = ? order by child_index",
                String.class, parent.getTxHash());
        assertThat(hashes).containsExactly(
                "11a25e31792be6a076e4259cf184d0fbb04c777e24b354b280cecddfeb319432",
                "f1a2b8379f2dbad65f2c02d501e0cf299238b3483c12f3b4e30722c16ada7932");
        assertThat(count("select count(*) from transaction")).isOne();
    }

    @Test
    void ordinaryConwayPaymentKeepsItsOutpointAndFee() throws Exception {
        var transaction = TransactionBodySerializer.INSTANCE.read(fixtureBytes("conway-control"), Era.Conway);
        assertThat(transaction.getTxHash()).isEqualTo("3b2fa5972472e3646c582c2fc2a150e897f5076c6b2e8264a3c27dc9bf6e33c9");
        adopt(transaction, true, 130_121_775L);
        assertThat(count("select count(*) from transaction_child")).isZero();
        assertThat(db.queryForList("select fee from transaction where tx_hash = ?", Long.class, transaction.getTxHash()))
                .containsExactly(200_000L);
        assertThat(db.queryForList("select lovelace_amount from address_utxo where tx_hash = ? and output_index = 0",
                Long.class, transaction.getTxHash())).containsExactly(10_000_000_000L);
    }

    private void assertPayment(String address) {
        assertThat(db.queryForList("select child_tx_hash from transaction_child where parent_tx_hash = ? and child_index = 0",
                String.class, PARENT)).containsExactly(CHILD);
        assertThat(db.queryForList("select parent_tx_hash from transaction_child where child_tx_hash = ?",
                String.class, CHILD)).containsExactly(PARENT);
        assertThat(db.queryForList("select lovelace_amount from address_utxo where tx_hash = ? and output_index = 0 and owner_addr = ?",
                Long.class, CHILD, address)).containsExactly(74_000_000L);
        assertThat(count("select count(*) from transaction")).isOne();
        assertThat(db.queryForObject("select sum(fee) from transaction", Long.class)).isEqualTo(192_760L);
    }

    private static TransactionBody fixture(String name) throws Exception {
        return TransactionBodySerializer.INSTANCE.read(CborSpan.of(fixtureBytes(name)).get(0).bytes(), Era.Dijkstra);
    }

    private static byte[] fixtureBytes(String name) throws Exception {
        String hex = new ClassPathResource("nested-transaction/" + name + ".hex")
                .getContentAsString(StandardCharsets.US_ASCII).strip();
        return HexUtil.decodeHexString(hex);
    }

    // Review projection of parentage and ordinary outputs. Invalid parents retain their declared collateral here.
    private void adopt(TransactionBody parent, boolean valid, long slot) {
        int inserted = db.update("insert into transaction (tx_hash, slot, fee, invalid) values (?, ?, ?, ?) on conflict do nothing",
                parent.getTxHash(), slot, valid ? parent.getFee() : parent.getTotalCollateral(), !valid);
        if (inserted == 0 || !valid) {
            return;
        }
        var children = parent.getSubTransactions();
        if (children != null) {
            for (int index = 0; index < children.size(); index++) {
                var child = children.get(index).getBody();
                db.update("insert into transaction_child (parent_tx_hash, child_index, child_tx_hash) values (?, ?, ?)",
                        parent.getTxHash(), index, child.getTxHash());
                writeOutputs(child, slot);
            }
        }
        writeOutputs(parent, slot);
    }

    private void writeOutputs(TransactionBody body, long slot) {
        for (int index = 0; index < body.getOutputs().size(); index++) {
            var output = body.getOutputs().get(index);
            var lovelace = output.getAmounts().stream().filter(amount -> "lovelace".equals(amount.getUnit()))
                    .map(Amount::getQuantity).findFirst().orElseThrow();
            db.update("insert into address_utxo (tx_hash, output_index, slot, owner_addr, lovelace_amount) values (?, ?, ?, ?, ?)",
                    body.getTxHash(), index, slot, output.getAddress(), lovelace);
        }
    }

    private int count(String sql) {
        return db.queryForObject(sql, Integer.class);
    }
}
