package com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.processor;

import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.plutus.spec.MapPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.model.FungibleTokenMetadata;
import com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.parser.Cip68DatumParser;
import com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.service.Cip68TokenService;
import com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.storage.Cip68StorageReaderImpl;
import com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.storage.impl.model.Cip68Metadata;
import com.bloxbean.cardano.yaci.store.extensions.assetstore.cip68.storage.impl.repository.Cip68MetadataRepository;
import com.bloxbean.cardano.yaci.store.utxo.domain.AddressUtxoEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.TxInputOutput;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Runs {@link Cip68Processor} against a real H2 {@code cip68_metadata} table created by the module's
 * own migration, so a value the parser lets through but the column rejects shows up as a flush
 * failure here instead of as a stopped sync in production.
 */
@DataJpaTest(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.sql.init.schema-locations=classpath*:db/store/h2/V0_1700_*.sql"
})
@DisplayName("Cip68Processor on H2")
class Cip68ProcessorH2IT {

    private static final String POLICY_ID = "aabbccdd11223344aabbccdd11223344aabbccdd11223344aabbccdd";
    private static final String REF_NFT_ASSET_NAME = "000643b0464c4454";
    private static final String TX_HASH = "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890";

    @SpringBootConfiguration
    @EntityScan(basePackageClasses = Cip68Metadata.class)
    @EnableJpaRepositories(basePackageClasses = Cip68MetadataRepository.class)
    static class Config {
    }

    @Autowired
    private Cip68MetadataRepository repository;

    @Autowired
    private EntityManager entityManager;

    private Cip68Processor processor;

    @BeforeEach
    void setUp() {
        processor = new Cip68Processor(new Cip68TokenService(repository), new Cip68DatumParser(), repository);
    }

    @Test
    void storesAnythingTheChainHoldsWithoutALengthCap() {
        // the columns are TEXT: a long name, and one whose characters take two UTF-16 units each, are stored as written
        String longName = "N".repeat(5_000) + "🚀".repeat(300);
        processAndFlush(longName);

        assertThat(repository.findAll())
                .singleElement()
                .satisfies(m -> assertThat(m.getName()).isEqualTo(longName));
    }

    @Test
    void storesTheValidationErrorsAsJsonAndReadsThemBack() {
        // a version that is not an integer: indexed, with the error
        processor.processTransaction(eventWithDatum(datum("A name", true, BytesPlutusData.of("one"))));
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findAll()).singleElement().satisfies(m ->
                assertThat(m.getValidationErrors()).singleElement().satisfies(e -> {
                    assertThat(e.cip()).isEqualTo("CIP-68");
                    assertThat(e.subStandard()).isNull();
                    assertThat(e.fieldName()).isEqualTo("version");
                    assertThat(e.fieldCategory().name()).isEqualTo("MANDATORY");
                    assertThat(e.code()).isEqualTo("invalid_version");
                }));
    }

    @Test
    void theBlocksOfABatchAreIndexedInChainOrderWhateverOrderTheyArrivedIn() {
        // a parallel sync can deliver the later block first: the datum cleared in it (an empty map, no user token) is
        // stored only if the earlier mint is, which the earlier block saves first within the same transaction
        processor.collectForBatch(eventAt(2L, 500L, "d8799fa001ff"));
        processor.collectForBatch(eventAt(1L, 100L, datum("A name", true)));
        processor.indexBatchInChainOrder(new CommitEvent<>(EventMetadata.builder().block(2L).build(), List.of()));
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findAll()).extracting(Cip68Metadata::getSlot).containsExactlyInAnyOrder(100L, 500L);
        assertThat(repository.findFirstByPolicyIdAndAssetNameOrderBySlotDescLedgerTxIndexDesc(POLICY_ID, REF_NFT_ASSET_NAME))
                .hasValueSatisfying(latest -> assertThat(latest.getName()).isNull());
    }

    // A transaction can spend an output created earlier in its block. The rows of a block are saved after its last
    // transaction, so "is the reference NFT already indexed" must see the rows of the earlier transactions too.

    @Test
    void metadataClearedByALaterTransactionOfTheBlockThatMintedTheTokenIsStored() {
        // tx 0 mints the reference NFT with its 333 token and a name; tx 1 spends it and clears the datum (an empty map,
        // no user token), which is stored only if the reference NFT is known to be indexed
        AddressUtxoEvent block = blockOf(1L, 100L,
                transaction("a", output("a", 0, 0, POLICY_ID + REF_NFT_ASSET_NAME, datum("Initial name", true)),
                        output("a", 0, 1, FT_UNIT, null)),
                transaction("b", output("b", 1, 0, POLICY_ID + REF_NFT_ASSET_NAME, "d8799fa001ff")));

        processor.collectForBatch(block);
        processor.indexBatchInChainOrder(new CommitEvent<>(EventMetadata.builder().block(1L).build(), List.of()));
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findAll()).extracting(Cip68Metadata::getTxIndex).containsExactlyInAnyOrder(0, 1);
        assertThat(repository.findFirstByPolicyIdAndAssetNameOrderBySlotDescLedgerTxIndexDesc(POLICY_ID, REF_NFT_ASSET_NAME))
                .hasValueSatisfying(latest -> assertThat(latest.getName()).isNull());
    }

    @Test
    void aDatumWithOnlyThe222NftInALaterTransactionOfTheBlockThatMintedThe333TokenIsStored() {
        // tx 0 mints the reference NFT with its 333 token; tx 1 updates the datum with the 222 NFT and no 333 or 444
        // token, which is stored only if the reference NFT is known to be indexed
        AddressUtxoEvent block = blockOf(1L, 100L,
                transaction("a", output("a", 0, 0, POLICY_ID + REF_NFT_ASSET_NAME, datum("Initial name", true)),
                        output("a", 0, 1, FT_UNIT, null)),
                transaction("b", output("b", 1, 0, POLICY_ID + REF_NFT_ASSET_NAME, datum("Updated name", true)),
                        output("b", 1, 1, POLICY_ID + "000de140" + REF_NFT_ASSET_NAME.substring(8), null)));

        processor.collectForBatch(block);
        processor.indexBatchInChainOrder(new CommitEvent<>(EventMetadata.builder().block(1L).build(), List.of()));
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findFirstByPolicyIdAndAssetNameOrderBySlotDescLedgerTxIndexDesc(POLICY_ID, REF_NFT_ASSET_NAME))
                .hasValueSatisfying(latest -> assertThat(latest.getName()).isEqualTo("Updated name"));
    }

    @ParameterizedTest
    @CsvSource({"a, b", "b, a"})
    void theParentsDatumIsServedOverTheOneOfItsSubTransaction(String child, String parent) {
        // The child mints the token and the parent updates its datum; both have the parent's tx_index
        processor.collectForBatch(blockOf(1L, 100L,
                transaction(child, 5, output(child, 3, 0, POLICY_ID + REF_NFT_ASSET_NAME, datum("Child", true)),
                        output(child, 3, 1, FT_UNIT, null)),
                transaction(parent, 6, output(parent, 3, 0, POLICY_ID + REF_NFT_ASSET_NAME, datum("Parent", true)))));
        processor.indexBatchInChainOrder(new CommitEvent<>(EventMetadata.builder().block(1L).build(), List.of()));
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findAll())
                .extracting(Cip68Metadata::getName, Cip68Metadata::getTxIndex, Cip68Metadata::getLedgerTxIndex)
                .containsExactlyInAnyOrder(tuple("Child", 3, 5), tuple("Parent", 3, 6));
        Cip68StorageReaderImpl reader = new Cip68StorageReaderImpl(new Cip68TokenService(repository));
        assertThat(reader.findBySubject(FT_UNIT)).hasValueSatisfying(token -> assertThat(token.name()).isEqualTo("Parent"));
        assertThat(reader.findBySubjects(List.of(FT_UNIT), List.of()).get(FT_UNIT).name()).isEqualTo("Parent");
    }

    private static final String FT_UNIT = POLICY_ID + "0014df10" + REF_NFT_ASSET_NAME.substring(8);

    private static AddressUtxoEvent blockOf(long block, long slot, TxInputOutput... transactions) {
        return AddressUtxoEvent.builder()
                .metadata(EventMetadata.builder().block(block).slot(slot).build())
                .txInputOutputs(List.of(transactions))
                .build();
    }

    /** A transaction of a block without sub-transactions: its ledger position is its index. */
    private static TxInputOutput transaction(String hashChar, AddressUtxo... outputs) {
        return transaction(hashChar, outputs[0].getTxIndex(), outputs);
    }

    private static TxInputOutput transaction(String hashChar, int ledgerTxIndex, AddressUtxo... outputs) {
        return TxInputOutput.builder().txHash(hashChar.repeat(64)).outputs(List.of(outputs)).ledgerTxIndex(ledgerTxIndex).build();
    }

    private static AddressUtxo output(String hashChar, int txIndex, int outputIndex, String unit, String inlineDatum) {
        return AddressUtxo.builder()
                .txHash(hashChar.repeat(64))
                .txIndex(txIndex)
                .outputIndex(outputIndex)
                .inlineDatum(inlineDatum)
                .amounts(List.of(Amt.builder().unit(unit).quantity(BigInteger.ONE).build()))
                .build();
    }

    @Test
    void aTokenWithAnEmptyNameIsIndexedAndServedApartFromANamedTokenOfTheSamePolicy() {
        // the name after the label prefix can be empty, as the ledger allows (PBG Token on mainnet): the reference NFT is
        // 000643b0 alone and the fungible token 0014df10 alone. Minted with a named token of the same policy in one transaction.
        AddressUtxo emptyNameRef = output(0, POLICY_ID + "000643b0", datum("Empty name", true));
        AddressUtxo namedRef = output(1, POLICY_ID + REF_NFT_ASSET_NAME, datum("Named", true));
        AddressUtxo userTokens = output(2, POLICY_ID + "0014df10", null);
        userTokens.setAmounts(List.of(
                Amt.builder().unit(POLICY_ID + "0014df10").quantity(BigInteger.valueOf(1_000)).build(),
                Amt.builder().unit(POLICY_ID + "0014df10" + REF_NFT_ASSET_NAME.substring(8)).quantity(BigInteger.valueOf(1_000)).build()));
        processor.processTransaction(AddressUtxoEvent.builder()
                .metadata(EventMetadata.builder().slot(100L).build())
                .txInputOutputs(List.of(TxInputOutput.builder().outputs(List.of(emptyNameRef, namedRef, userTokens)).ledgerTxIndex(0).build()))
                .build());
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findAll())
                .extracting(Cip68Metadata::getAssetName, Cip68Metadata::getLabel)
                .containsExactlyInAnyOrder(tuple("000643b0", 333), tuple(REF_NFT_ASSET_NAME, 333));

        Cip68StorageReaderImpl reader = new Cip68StorageReaderImpl(new Cip68TokenService(repository));
        String emptyNameSubject = POLICY_ID + "0014df10";
        String namedSubject = POLICY_ID + "0014df10" + REF_NFT_ASSET_NAME.substring(8);
        assertThat(reader.findBySubject(emptyNameSubject)).hasValueSatisfying(t -> assertThat(t.name()).isEqualTo("Empty name"));
        assertThat(reader.findBySubject(namedSubject)).hasValueSatisfying(t -> assertThat(t.name()).isEqualTo("Named"));
        // the batch reads both with the native query, keyed by policy id and asset name together
        Map<String, FungibleTokenMetadata> batch = reader.findBySubjects(List.of(emptyNameSubject, namedSubject), List.of());
        assertThat(batch).containsOnlyKeys(emptyNameSubject, namedSubject);
        assertThat(batch.get(emptyNameSubject).name()).isEqualTo("Empty name");
        assertThat(batch.get(namedSubject).name()).isEqualTo("Named");
    }

    @Test
    void aDescriptionGivenAsAListOfByteStringsIsStoredAndServedWithNoError() {
        // a long text split into a list the way CIP-25 does (Awkward Seal on mainnet): accepted as the description
        MapPlutusData properties = new MapPlutusData();
        properties.put(BytesPlutusData.of("name"), BytesPlutusData.of("Awkward Seal"));
        properties.put(BytesPlutusData.of("description"), ListPlutusData.of(
                BytesPlutusData.of("That awkward moment when you called yourself Snekfun\u2026 but everyone"),
                BytesPlutusData.of("\u2019s having fun on Solada.")));
        String inlineDatum;
        try {
            inlineDatum = HexUtil.encodeHexString(CborSerializationUtil.serialize(
                    ConstrPlutusData.of(0, properties, BigIntPlutusData.of(1)).serialize()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        AddressUtxo ref = output(0, POLICY_ID + REF_NFT_ASSET_NAME, inlineDatum);
        AddressUtxo userToken = output(1, POLICY_ID + "0014df10" + REF_NFT_ASSET_NAME.substring(8), null);
        processor.processTransaction(AddressUtxoEvent.builder()
                .metadata(EventMetadata.builder().slot(100L).build())
                .txInputOutputs(List.of(TxInputOutput.builder().outputs(List.of(ref, userToken)).ledgerTxIndex(0).build()))
                .build());
        entityManager.flush();
        entityManager.clear();

        assertThat(repository.findAll()).singleElement().satisfies(row -> assertThat(row.getValidationErrors()).isEmpty());
        Cip68StorageReaderImpl reader = new Cip68StorageReaderImpl(new Cip68TokenService(repository));
        assertThat(reader.findBySubject(POLICY_ID + "0014df10" + REF_NFT_ASSET_NAME.substring(8))).hasValueSatisfying(token -> {
            assertThat(token.description()).isEqualTo("That awkward moment when you called yourself Snekfun\u2026 but everyone\u2019s having fun on Solada.");
            assertThat(token.validationErrors()).isEmpty();
        });
    }

    private static AddressUtxo output(int outputIndex, String unit, String inlineDatum) {
        return AddressUtxo.builder()
                .txHash(TX_HASH)
                .outputIndex(outputIndex)
                .txIndex(0)
                .inlineDatum(inlineDatum)
                .amounts(List.of(Amt.builder().unit(unit).quantity(BigInteger.ONE).build()))
                .build();
    }

    private static AddressUtxoEvent eventAt(long block, long slot, String inlineDatum) {
        AddressUtxoEvent event = eventWithDatum(inlineDatum);
        return AddressUtxoEvent.builder()
                .metadata(EventMetadata.builder().block(block).slot(slot).build())
                .txInputOutputs(event.getTxInputOutputs())
                .build();
    }

    private void processAndFlush(String name) {
        processor.processTransaction(eventWithDatum(datum(name, true)));
        entityManager.flush();
    }

    private static AddressUtxoEvent eventWithDatum(String inlineDatum) {
        Amt refNft = Amt.builder()
                .unit(POLICY_ID + REF_NFT_ASSET_NAME)
                .quantity(BigInteger.ONE)
                .build();

        AddressUtxo utxo = AddressUtxo.builder()
                .txHash(TX_HASH)
                .txIndex(0)
                .inlineDatum(inlineDatum)
                .amounts(List.of(refNft))
                .build();

        return AddressUtxoEvent.builder()
                .metadata(EventMetadata.builder().slot(100L).build())
                .txInputOutputs(List.of(TxInputOutput.builder().outputs(List.of(utxo)).ledgerTxIndex(0).build()))
                .build();
    }

    private static String datum(String name, boolean withDescription) {
        return datum(name, withDescription, BigIntPlutusData.of(1));
    }

    private static String datum(String name, boolean withDescription, PlutusData version) {
        MapPlutusData properties = new MapPlutusData();
        properties.put(BytesPlutusData.of("name"), BytesPlutusData.of(name));
        if (withDescription) {
            properties.put(BytesPlutusData.of("description"), BytesPlutusData.of("Desc"));
        }

        ConstrPlutusData datum = ConstrPlutusData.of(0, properties, version);
        try {
            return HexUtil.encodeHexString(CborSerializationUtil.serialize(datum.serialize()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
