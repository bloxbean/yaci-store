package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The writer over preview's real blocks of epochs 0-8, seeded once into yaci's block table. */
@Testcontainers(disabledWithoutDocker = true)
class NonceWriterPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private static DriverManagerDataSource yaciDs;
    private static Map<Integer, String> golden;
    private JdbcTemplate jdbc;
    private NonceWriter writer;

    @BeforeAll
    static void seedPreview() throws Exception {
        DriverManagerDataSource admin = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        new JdbcTemplate(admin).execute("create schema " + YACI_SCHEMA);
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA + "&reWriteBatchedInserts=true",
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        List<Object[]> blocks = new ArrayList<>();
        for (PreviewNonceFixture.Row r : PreviewNonceFixture.rows()) {
            blocks.add(new Object[]{String.format("%064x", r.number()), r.number(), r.slot(), r.epoch(), r.epochSlot(),
                    r.era(), r.prevHash(), json(r.nonceVrf()), json(r.vrfResult())});
        }
        new JdbcTemplate(yaciDs).batchUpdate("insert into block (hash, number, slot, epoch, epoch_slot, era, prev_hash, "
                + "nonce_vrf, vrf_result) values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)", blocks);
        golden = PreviewNonceFixture.golden();
    }

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(yaciDs);
        jdbc.execute("drop schema if exists cexplorer cascade");
        jdbc.update("delete from epoch_param");
        // yaci's epoch_param rows of the TPraos epochs; preview's extra entropy is neutral
        jdbc.update("insert into epoch_param (epoch, params) select e, '{\"protocol_major_ver\":6,\"extra_entropy\":\"0,\"}'::jsonb from generate_series(0, 2) e");
        jdbc.update("insert into epoch_param (epoch, params) select e, '{\"protocol_major_ver\":7}'::jsonb from generate_series(3, 9) e");
        DbSyncCompatProperties properties = new DbSyncCompatProperties();
        new SchemaInstaller(yaciDs, properties).install();
        writer = new NonceWriter(yaciDs, properties.getSchema(), PreviewNonceFixture.calculator(), PreviewNonceFixture.genesis());
    }

    /** One call crossing every boundary from an empty table writes epochs 0-8, each at the first block of its epoch. */
    @Test
    void writesBoundaryRow() {
        assertThat(writer.writeBoundary(7)).isEqualTo(9);

        List<Map<String, Object>> rows = jdbc.queryForList("select epoch, encode(nonce, 'hex') nonce, slot, block, "
                + "evolving_nonce is not null ev, candidate_nonce is not null ca, lab_nonce is null no_lab "
                + "from cexplorer.epoch_nonce order by epoch");
        assertThat(rows).hasSize(9);
        for (Map<String, Object> row : rows) {
            int epoch = (Integer) row.get("epoch");
            Map<String, Object> first = jdbc.queryForMap("select number, slot from block where epoch = ? order by slot limit 1", epoch);
            assertThat(row).as("epoch " + epoch)
                    .containsEntry("nonce", golden.get(epoch))
                    .containsEntry("block", first.get("number"))
                    .containsEntry("slot", first.get("slot"))
                    .containsEntry("ev", true).containsEntry("ca", true)
                    .containsEntry("no_lab", epoch == 0);
        }
        // the epoch_param view reads the nonce
        assertThat(jdbc.queryForObject("select encode(nonce, 'hex') from cexplorer.epoch_param where epoch_no = 3", String.class))
                .isEqualTo(golden.get(3));

        // already written: nothing to do
        assertThat(writer.writeBoundary(7)).isZero();
        assertThat(writer.writeBoundary(3)).isZero();
    }

    /** Boundaries one at a time, as the worker meets them, give the same rows as one call. */
    @Test
    void oneBoundaryAtATime() {
        for (int completed = -1; completed <= 7; completed++) {
            assertThat(writer.writeBoundary(completed)).as("completed " + completed).isEqualTo(1);
        }
        assertThat(jdbc.queryForList("select encode(nonce, 'hex') from cexplorer.epoch_nonce order by epoch", String.class))
                .containsExactlyElementsOf(golden.values().stream().limit(9).toList());
    }

    /**
     * Byron epoch boundary blocks (era 1, no VRF, the number of the previous epoch's last block, prev_hash that block)
     * contribute nothing to the nonce: with one at the start of each of epochs 1-8 the nonces are unchanged.
     */
    @Test
    void epochBoundaryBlocksDoNotChangeTheNonce() {
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, era, prev_hash) "
                + "select rpad('ebb' || l.epoch, 64, 'e'), l.number, l.slot + 1, l.epoch + 1, null, 1, l.hash "
                + "from (select distinct on (epoch) epoch, number, slot, hash from block where epoch between 0 and 7 "
                + "      order by epoch, slot desc) l");
        try {
            assertThat(jdbc.queryForObject("select count(*) from block where hash like 'ebb%'", Integer.class)).isEqualTo(8);
            writer.writeBoundary(7);
            assertThat(jdbc.queryForList("select encode(nonce, 'hex') from cexplorer.epoch_nonce order by epoch", String.class))
                    .containsExactlyElementsOf(golden.values().stream().limit(9).toList());
        } finally {
            jdbc.update("delete from block where hash like 'ebb%'");
        }
    }

    /** The next epoch starts from the latest row's stored state, never from genesis. */
    @Test
    void resumesFromTheLatestRow() {
        writer.writeBoundary(4);
        jdbc.update("delete from cexplorer.epoch_nonce where epoch >= 3");
        writer.writeBoundary(4);
        assertThat(jdbc.queryForList("select encode(nonce, 'hex') from cexplorer.epoch_nonce order by epoch", String.class))
                .containsExactlyElementsOf(golden.values().stream().limit(6).toList());

        // a changed stored state changes what follows: the writer used the row, not a replay from genesis
        jdbc.update("delete from cexplorer.epoch_nonce where epoch >= 3");
        jdbc.update("update cexplorer.epoch_nonce set evolving_nonce = decode(repeat('00', 32), 'hex') where epoch = 2");
        writer.writeBoundary(2);
        assertThat(jdbc.queryForObject("select encode(nonce, 'hex') from cexplorer.epoch_nonce where epoch = 3", String.class))
                .isNotEqualTo(golden.get(3));
    }

    /**
     * The genesis nonce is the first Shelley epoch's only when yaci's history starts at the chain start: a yaci synced
     * from a later point (store.cardano.sync-start-slot) has its first Shelley block mid-chain.
     */
    @Test
    void historyThatDoesNotStartAtTheChainStartFails() {
        jdbc.update("update block set number = number + 100000");
        try {
            assertThatThrownBy(() -> writer.writeBoundary(1)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("block 100000").hasMessageContaining("sync-start-slot");
            assertThat(jdbc.queryForObject("select count(*) from cexplorer.epoch_nonce", Integer.class)).isZero();
        } finally {
            jdbc.update("update block set number = number - 100000");
        }
    }

    /** A TPraos epoch's nonce needs yaci's extra entropy; without its epoch_param row the writer fails and retries later. */
    @Test
    void missingExtraEntropyOfATPraosEpochFails() {
        jdbc.update("delete from epoch_param where epoch = 2");

        assertThatThrownBy(() -> writer.writeBoundary(1)).isInstanceOf(IllegalStateException.class).hasMessageContaining("epoch 2");
        assertThat(jdbc.queryForObject("select max(epoch) from cexplorer.epoch_nonce", Integer.class)).isEqualTo(1);
    }

    /** Extra entropy of a TPraos epoch is combined into its nonce. */
    @Test
    void extraEntropyFromYaciEpochParam() {
        String entropy = "d982e06fd33e7440b43cefad529b7ecafbaa255e38178ad4189a37e4ce9bf1fa";
        jdbc.update("update epoch_param set params = ?::jsonb where epoch = 2", "{\"extra_entropy\":\"1," + entropy + "\"}");

        writer.writeBoundary(1);

        byte[] withEntropy = jdbc.queryForObject("select nonce from cexplorer.epoch_nonce where epoch = 2", byte[].class);
        byte[] expected = com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(
                java.util.HexFormat.of().parseHex(golden.get(2) + entropy));
        assertThat(withEntropy).isEqualTo(expected);
    }

    private static String json(String output) {
        return output == null ? null : "{\"output\":\"" + output + "\"}";
    }
}
