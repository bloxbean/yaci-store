package com.bloxbean.cardano.yaci.store.utxo.processor;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.store.events.RollbackEvent;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import com.bloxbean.cardano.yaci.store.transaction.TransactionStoreConfiguration;
import com.bloxbean.cardano.yaci.store.transaction.TransactionStoreProperties;
import com.bloxbean.cardano.yaci.store.transaction.processor.TransactionProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two Musashi transactions with a sub-transaction each, where the second sub-transaction spends the output of the
 * first, written by the real processors to PostgreSQL. A rollback and replay must leave the rows of a clean run, also
 * when a stop left only some of the writers committed.
 */
@SpringBootTest
@Import({TransactionStoreConfiguration.class, SubTransactionRecoveryPostgresIT.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class SubTransactionRecoveryPostgresIT {
    private static final String PARENT = "14df99257037641548be241908daaa551b9ce2ea8e7a516bf7ec59a345e43ec8";
    private static final String CHILD = "d4b4e00590cc052815db3a42caa7cbd009730ac00920146e44a3e2271c1df95d";
    private static final String NEXT_PARENT = "4f7b6908125ccef49d4220639eeec23ab2bf45bc0fcb18ef83e7bde87236aeb0";
    private static final String NEXT_CHILD = "54c0e59eb8f215a64f8face0f936535046da29c0e352b6b47c3ab5ab7aece2cf";
    private static final long SLOT = 1_000;
    private static final long NEXT_SLOT = 1_040;

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PG::getJdbcUrl);
        registry.add("spring.datasource.username", PG::getUsername);
        registry.add("spring.datasource.password", PG::getPassword);
    }

    @TestConfiguration
    static class Config {
        @Bean
        TransactionStoreProperties transactionStoreProperties() {
            return TransactionStoreProperties.builder().saveWitness(true).build();
        }
    }

    @Autowired
    private ApplicationEventPublisher publisher;
    @Autowired
    private UtxoProcessor utxoProcessor;
    @Autowired
    private TransactionProcessor transactionProcessor;
    @Autowired
    private JdbcTemplate jdbc;

    private TransactionEvent block;
    private TransactionEvent nextBlock;
    private List<String> cleanRun;

    @BeforeEach
    void cleanRun() throws Exception {
        block = MusashiTransactions.event("musashi-w51-4978", 4_978, SLOT, false);
        nextBlock = MusashiTransactions.event("musashi-w51-4980", 4_980, NEXT_SLOT, false);

        jdbc.execute("truncate transaction, transaction_witness, address_utxo, tx_input");
        publisher.publishEvent(block);
        commit(block);
        publisher.publishEvent(nextBlock);
        commit(nextBlock);
        cleanRun = rows();
    }

    @Test
    void savesSubTransactionsNextToTheirParents() {
        assertThat(jdbc.queryForList("select tx_hash || ' ' || tx_index || ' ' || coalesce(parent_tx_hash, '-') || ' ' "
                + "|| coalesce(sub_tx_index::text, '-') || ' ' || coalesce(fee::text, '-') "
                + "from transaction order by slot, sub_tx_index nulls last", String.class)).containsExactly(
                CHILD + " 0 " + PARENT + " 0 -",
                PARENT + " 0 - - 1229663",
                NEXT_CHILD + " 0 " + NEXT_PARENT + " 0 -",
                NEXT_PARENT + " 0 - - 1196232");
        assertThat(jdbc.queryForList("select spent_tx_hash from tx_input where tx_hash = ? and output_index = 0",
                String.class, CHILD)).containsExactly(NEXT_CHILD);
    }

    @Test
    void rollbackRemovesSubTransactionsAndReplayRestoresThem() {
        rollbackTo(SLOT);
        assertThat(jdbc.queryForList("select tx_hash from transaction", String.class))
                .containsExactlyInAnyOrder(CHILD, PARENT);
        assertThat(jdbc.queryForList("select spent_tx_hash from tx_input where tx_hash = ?", String.class, CHILD))
                .isEmpty();

        publisher.publishEvent(nextBlock);
        commit(nextBlock);
        assertThat(rows()).isEqualTo(cleanRun);
    }

    @Test
    void replayAfterAStopWithOnlyOneWriterCommitted() {
        rollbackTo(SLOT);
        utxoProcessor.handleTransactionEvent(nextBlock);
        assertThat(rows()).isNotEqualTo(cleanRun);

        rollbackTo(SLOT);
        publisher.publishEvent(nextBlock);
        commit(nextBlock);
        assertThat(rows()).isEqualTo(cleanRun);
    }

    @Test
    void parallelBatchAndItsReplayAfterAStopMatchTheSequentialRun() {
        rollbackTo(SLOT - 1);
        assertThat(rows()).isEmpty();

        // The later block's outputs and the earlier block's transactions were committed, the rest was not.
        utxoProcessor.handleTransactionEvent(nextBlock);
        transactionProcessor.handleTransactionEvent(block);
        rollbackTo(SLOT - 1);
        assertThat(rows()).isEmpty();

        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> publisher.publishEvent(nextBlock)),
                CompletableFuture.runAsync(() -> publisher.publishEvent(block))).join();
        commit(nextBlock);
        assertThat(rows()).isEqualTo(cleanRun);
    }

    private void commit(TransactionEvent event) {
        publisher.publishEvent(new CommitEvent<>(event.getMetadata(), List.of()));
    }

    private void rollbackTo(long slot) {
        publisher.publishEvent(RollbackEvent.builder().rollbackTo(new Point(slot, "block"))
                .currentPoint(new Point(NEXT_SLOT, "block4980")).build());
    }

    private List<String> rows() {
        return List.of("transaction", "transaction_witness", "address_utxo", "tx_input").stream()
                .flatMap(table -> jdbc.queryForList("select '" + table + " ' || (to_jsonb(t) - 'update_datetime')::text "
                        + "from " + table + " t order by 1", String.class).stream())
                .toList();
    }
}
