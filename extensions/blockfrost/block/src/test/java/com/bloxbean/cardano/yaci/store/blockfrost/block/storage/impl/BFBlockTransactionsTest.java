package com.bloxbean.cardano.yaci.store.blockfrost.block.storage.impl;

import com.bloxbean.cardano.yaci.store.blockfrost.block.storage.impl.model.BFBlockTxCborRow;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BFBlockTransactionsTest {
    @Test
    void blockTransactionsLeaveOutSubTransactions() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID()
                + ";DATABASE_TO_LOWER=TRUE")) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            dsl.execute("create table transaction (tx_hash varchar, block bigint, tx_index int, parent_tx_hash varchar)");
            dsl.execute("create table transaction_cbor (tx_hash varchar, cbor_data binary varying)");
            dsl.execute("insert into transaction values ('a', 10, 0, null), ('c1', 10, 1, 'b'), ('c2', 10, 1, 'b'), "
                    + "('b', 10, 1, null), ('d', 10, 2, null)");
            dsl.execute("insert into transaction_cbor select tx_hash, x'00' from transaction");

            var reader = new BFBlocksStorageReaderImpl(dsl);
            assertThat(reader.findBlockTxHashes(10, 0, 100, Order.asc)).containsExactly("a", "b", "d");
            assertThat(reader.findBlockTxHashes(10, 1, 2, Order.asc)).containsExactly("d");
            assertThat(reader.findBlockTxCbor(10, 0, 100, Order.desc)).extracting(BFBlockTxCborRow::txHash)
                    .containsExactly("d", "b", "a");
        }
    }
}
