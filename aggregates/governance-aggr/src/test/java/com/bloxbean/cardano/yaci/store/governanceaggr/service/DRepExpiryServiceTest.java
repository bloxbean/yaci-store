package com.bloxbean.cardano.yaci.store.governanceaggr.service;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.store.core.domain.CardanoEra;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import com.bloxbean.cardano.yaci.store.governanceaggr.storage.impl.repository.GovEpochActivityRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DRepExpiryServiceTest {

    private static final String DREP_HASH = "967c86ac16aea79dea7609c8b186f91c259a458a00e7d4ed3a7f9d3a";

    @Mock
    private EraService eraService;
    @Mock
    private GovEpochActivityRepository govEpochActivityRepository;

    private JdbcTemplate jdbcTemplate;
    private DRepExpiryService dRepExpiryService;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.h2.Driver");
        dataSource.setUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");

        jdbcTemplate = new JdbcTemplate(dataSource);
        var namedJdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
        var dsl = DSL.using(dataSource, SQLDialect.H2);

        dRepExpiryService = new DRepExpiryService(
                namedJdbcTemplate,
                eraService,
                govEpochActivityRepository,
                dsl,
                new ObjectMapper());

        createSchema();

        when(eraService.getEras()).thenReturn(List.of(CardanoEra.builder()
                .era(Era.Conway)
                .startSlot(42_508_827L)
                .build()));
        when(eraService.getEpochNo(Era.Conway, 42_508_827L)).thenReturn(492);
    }

    @Test
    void activeUntilCountsFirstConwayEpochDormancyBeforeFirstProposal() {
        // The first Conway epoch has no proposal visible at its boundary, so it
        // contributes one pending dormant epoch before any in-epoch events.
        when(govEpochActivityRepository.findDormantEpochsInEpochRange(492, 492))
                .thenReturn(Set.of(492));

        insertEpochParam(492, 9, 20, 60);

        // The DRep registers before the first proposal in epoch 492. PV9
        // registration stores 492 + 20, then the proposal flushes the pending
        // first-Conway dormant epoch into active_until.
        insertDRepRegistration(492, 42_509_000L);
        insertProposal("first-conway-proposal", 492, 42_510_000L);
        insertDRepDist(493);

        dRepExpiryService.calculateAndUpdateExpiryForEpoch(493);

        Integer activeUntil = jdbcTemplate.queryForObject("""
                SELECT active_until
                FROM drep_dist
                WHERE epoch = 493
                  AND drep_hash = ?
                """, Integer.class, DREP_HASH);

        assertThat(activeUntil).isEqualTo(513);
    }

    @Test
    void activeUntilTreatsRatifiedProposalStatusEpochAsNonDormant() {
        // Proposal status at epoch 493 represents proposal presence at the
        // boundary, so epoch 493 must not be counted as dormant.
        when(govEpochActivityRepository.findDormantEpochsInEpochRange(492, 580))
                .thenReturn(Set.of());

        insertEpochParam(492, 9, 20, 60);
        insertEpochParam(493, 9, 20, 60);
        insertEpochParam(580, 9, 20, 60);

        // This mirrors a proposal submitted at Conway start and observed as
        // RATIFIED in epoch 493, followed by a later proposal that flushes the
        // dormant counter accumulated after the DRep registration.
        insertDRepRegistration();
        insertProposal("proposal-at-era-start", 492, 42_510_119L);
        insertProposalStatus("proposal-at-era-start", 493, "RATIFIED");
        insertProposal("proposal-flush", 580, 50_184_338L);
        insertDRepDist(581);

        dRepExpiryService.calculateAndUpdateExpiryForEpoch(581);

        Integer activeUntil = jdbcTemplate.queryForObject("""
                SELECT active_until
                FROM drep_dist
                WHERE epoch = 581
                  AND drep_hash = ?
                """, Integer.class, DREP_HASH);

        assertThat(activeUntil).isEqualTo(600);
    }

    @Test
    void activeUntilTreatsExpiredProposalStatusEpochAsDormant() {
        // With lifetime 2, the epoch-492 proposal is active through epoch 494.
        // Its EXPIRED status in epoch 495 must not make that epoch non-dormant.
        when(govEpochActivityRepository.findDormantEpochsInEpochRange(492, 580))
                .thenReturn(Set.of());

        insertEpochParam(492, 9, 20, 2);
        insertEpochParam(495, 9, 20, 60);
        insertEpochParam(580, 9, 20, 60);

        // The DRep registers in the expired-status epoch, so that epoch remains
        // dormant and is included in the later proposal flush.
        insertDRepRegistration(495, 42_700_000L);
        insertProposal("expires-before-registration", 492, 42_510_119L);
        insertProposalStatus("expires-before-registration", 493, "ACTIVE");
        insertProposalStatus("expires-before-registration", 494, "ACTIVE");
        insertProposalStatus("expires-before-registration", 495, "EXPIRED");
        insertProposal("proposal-flush", 580, 50_184_338L);
        insertDRepDist(581);

        dRepExpiryService.calculateAndUpdateExpiryForEpoch(581);

        Integer activeUntil = jdbcTemplate.queryForObject("""
                SELECT active_until
                FROM drep_dist
                WHERE epoch = 581
                  AND drep_hash = ?
                """, Integer.class, DREP_HASH);

        assertThat(activeUntil).isEqualTo(601);
    }

    private void createSchema() {
        jdbcTemplate.execute("""
                CREATE TABLE drep_dist (
                    drep_hash varchar(56),
                    drep_type varchar(40),
                    amount bigint,
                    epoch int,
                    active_until int,
                    expiry int,
                    primary key (drep_hash, drep_type, epoch)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE drep_registration (
                    tx_hash varchar(64) not null,
                    cert_index int not null,
                    tx_index int not null,
                    ledger_tx_index int not null,
                    type varchar(50),
                    drep_hash varchar(56),
                    cred_type varchar(40),
                    epoch int,
                    slot bigint,
                    primary key (tx_hash, cert_index)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE voting_procedure (
                    voter_hash varchar(56),
                    voter_type varchar(40),
                    epoch int,
                    slot bigint,
                    tx_index int,
                    ledger_tx_index int,
                    idx int
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE gov_action_proposal (
                    tx_hash varchar(64),
                    idx int,
                    epoch int,
                    slot bigint,
                    tx_index int,
                    ledger_tx_index int
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE gov_action_proposal_status (
                    gov_action_tx_hash varchar(64),
                    gov_action_index int,
                    type varchar(50),
                    status varchar(50),
                    epoch int
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE epoch_param (
                    epoch int primary key,
                    params varchar
                )
                """);
    }

    private void insertEpochParam(int epoch, int protocolMajorVersion, int dRepActivity, int govActionLifetime) {
        jdbcTemplate.update("""
                INSERT INTO epoch_param (epoch, params)
                VALUES (?, ?)
                """, epoch, """
                {"protocol_major_ver":%d,"drep_activity":%d,"gov_action_lifetime":%d}
                """.formatted(protocolMajorVersion, dRepActivity, govActionLifetime));
    }

    /**
     * A sub-transaction registers the DRep in its second certificate, and its parent, with the same tx_index, votes,
     * updates the DRep or submits a proposal at index 0. Epoch 492 is dormant: a PV9 registration stores 492 + 20, a
     * vote or an update after it takes the dormant epoch off, and a proposal after it adds the dormant epoch.
     */
    @ParameterizedTest
    @CsvSource({"vote, 511", "update, 511", "proposal, 513"})
    void activeUntilCountsAnActionOfTheParentAfterItsSubTransactionRegisteredTheDRep(String action, int expected) {
        when(govEpochActivityRepository.findDormantEpochsInEpochRange(492, 492))
                .thenReturn(Set.of(492));
        insertEpochParam(492, 9, 20, 60);
        insertDRepCertificate("child", 1, 0, "REG_DREP_CERT");
        switch (action) {
            case "vote" -> jdbcTemplate.update("""
                    INSERT INTO voting_procedure (voter_hash, voter_type, epoch, slot, tx_index, ledger_tx_index, idx)
                    VALUES (?, 'DREP_KEY_HASH', 492, 42509000, 0, 1, 0)
                    """, DREP_HASH);
            case "update" -> insertDRepCertificate("parent", 0, 1, "UPDATE_DREP_CERT");
            default -> jdbcTemplate.update("""
                    INSERT INTO gov_action_proposal (tx_hash, idx, epoch, slot, tx_index, ledger_tx_index)
                    VALUES ('parent', 0, 492, 42509000, 0, 1)
                    """);
        }
        insertDRepDist(493);

        dRepExpiryService.calculateAndUpdateExpiryForEpoch(493);

        assertThat(jdbcTemplate.queryForObject("SELECT active_until FROM drep_dist WHERE epoch = 493 AND drep_hash = ?",
                Integer.class, DREP_HASH)).isEqualTo(expected);
    }

    /** The second sub-transaction submits a proposal before the parent, with the same tx_index, registers the DRep. */
    @Test
    void activeUntilIgnoresAProposalOfASubTransactionWhoseParentRegistersTheDRep() {
        when(govEpochActivityRepository.findDormantEpochsInEpochRange(492, 492))
                .thenReturn(Set.of(492));
        insertEpochParam(492, 9, 20, 60);
        jdbcTemplate.update("""
                INSERT INTO gov_action_proposal (tx_hash, idx, epoch, slot, tx_index, ledger_tx_index)
                VALUES ('child2', 0, 492, 42509000, 0, 1)
                """);
        insertDRepCertificate("parent", 0, 2, "REG_DREP_CERT");
        insertDRepDist(493);

        dRepExpiryService.calculateAndUpdateExpiryForEpoch(493);

        assertThat(jdbcTemplate.queryForObject("SELECT active_until FROM drep_dist WHERE epoch = 493 AND drep_hash = ?",
                Integer.class, DREP_HASH)).isEqualTo(512);
    }

    private void insertDRepCertificate(String txHash, int certIndex, int ledgerTxIndex, String type) {
        jdbcTemplate.update("""
                INSERT INTO drep_registration
                    (tx_hash, cert_index, tx_index, ledger_tx_index, type, drep_hash, cred_type, epoch, slot)
                VALUES (?, ?, 0, ?, ?, ?, 'ADDR_KEYHASH', 492, 42509000)
                """, txHash, certIndex, ledgerTxIndex, type, DREP_HASH);
    }

    private void insertDRepRegistration() {
        // Default fixture: the DRep registers in epoch 493 after the Conway-start
        // proposal, matching the preprod mismatch scenario.
        insertDRepRegistration(493, 42596698);
    }

    private void insertDRepRegistration(int epoch, long slot) {
        jdbcTemplate.update("""
                INSERT INTO drep_registration
                    (tx_hash, cert_index, tx_index, ledger_tx_index, type, drep_hash, cred_type, epoch, slot)
                VALUES ('drep-reg', 0, 0, 0, 'REG_DREP_CERT', ?, 'ADDR_KEYHASH', ?, ?)
                """, DREP_HASH, epoch, slot);
    }

    private void insertProposal(String txHash, int epoch, long slot) {
        jdbcTemplate.update("""
                INSERT INTO gov_action_proposal
                    (tx_hash, idx, epoch, slot, tx_index, ledger_tx_index)
                VALUES (?, 0, ?, ?, 0, 0)
                """, txHash, epoch, slot);
    }

    private void insertProposalStatus(String txHash, int epoch, String status) {
        jdbcTemplate.update("""
                INSERT INTO gov_action_proposal_status
                    (gov_action_tx_hash, gov_action_index, type, status, epoch)
                VALUES (?, 0, 'PARAMETER_CHANGE_ACTION', ?, ?)
                """, txHash, status, epoch);
    }

    private void insertDRepDist(int epoch) {
        // Seed the row that calculateAndUpdateExpiryForEpoch updates.
        jdbcTemplate.update("""
                INSERT INTO drep_dist
                    (drep_hash, drep_type, amount, epoch)
                VALUES (?, 'ADDR_KEYHASH', 1, ?)
                """, DREP_HASH, epoch);
    }
}
