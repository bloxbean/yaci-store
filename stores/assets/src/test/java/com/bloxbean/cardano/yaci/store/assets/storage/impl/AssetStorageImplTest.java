package com.bloxbean.cardano.yaci.store.assets.storage.impl;

import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.store.assets.domain.MintType;
import com.bloxbean.cardano.yaci.store.assets.domain.TxAsset;
import com.bloxbean.cardano.yaci.store.assets.processor.AssetMintBurnProcessor;
import com.bloxbean.cardano.yaci.store.assets.storage.AssetStorage;
import com.bloxbean.cardano.yaci.store.assets.storage.impl.mapper.AssetMapperImpl;
import com.bloxbean.cardano.yaci.store.assets.storage.impl.model.TxAssetEntity;
import com.bloxbean.cardano.yaci.store.assets.storage.impl.repository.TxAssetRepository;
import com.bloxbean.cardano.yaci.store.common.util.UUIDUtil;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.MintBurnEvent;
import com.bloxbean.cardano.yaci.store.events.domain.TxMintBurn;
import org.jooq.DSLContext;
import org.jooq.conf.RenderQuotedNames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jooq.autoconfigure.DefaultConfigurationCustomizer;
import org.springframework.boot.jooq.test.autoconfigure.AutoConfigureJooq;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.math.BigInteger;
import java.util.List;

import static com.bloxbean.cardano.yaci.store.assets.jooq.Tables.ASSETS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@DataJpaTest
@AutoConfigureJooq
@Import(AssetStorageImplTest.JooqTestConfig.class)
class AssetStorageImplTest {
    private static final String TX_HASH = "428eae79467035033f8365afcd2b0995afddb972042962e86640ba1f0395bb4e";
    private static final String POLICY = "d92e8da9e0439de648d6c44514e7021f04cb8fb57ecbd1018ad85de8";

    @Autowired
    private TxAssetRepository repository;

    @Autowired
    private DSLContext dsl;

    private AssetStorage assetStorage;

    @BeforeEach
    void setUp() {
        assetStorage = new AssetStorageImpl(repository, new AssetMapperImpl(), dsl);
    }

    @Test
    void saveAll_sameRowsTwice_keepsOneRowPerUnit() {
        //"a\u0000" and "a " are different units with the same sanitized asset name
        assetStorage.saveAll(List.of(txAsset("a ", POLICY + "6100", 1, 0), txAsset("a ", POLICY + "6120", 2, 0)));
        //Read with jOOQ, a JPA read here would keep stale entities for the read below
        assertThat(dsl.select(ASSETS.TX_INDEX).from(ASSETS).fetch(ASSETS.TX_INDEX)).containsOnly(0);
        assetStorage.saveAll(List.of(txAsset("a ", POLICY + "6100", 10, 3), txAsset("a ", POLICY + "6120", 20, 3)));

        List<TxAssetEntity> rows = repository.findAll();
        assertThat(rows).hasSize(2);
        assertThat(rows).extracting(TxAssetEntity::getId)
                .containsExactlyInAnyOrder(UUIDUtil.nameUUID(TX_HASH, POLICY + "6100"), UUIDUtil.nameUUID(TX_HASH, POLICY + "6120"));
        assertThat(rows).filteredOn(row -> row.getUnit().equals(POLICY + "6100"))
                .singleElement().satisfies(row -> assertThat(row.getQuantity()).isEqualTo(BigInteger.valueOf(10)));
        assertThat(rows).filteredOn(row -> row.getUnit().equals(POLICY + "6120"))
                .singleElement().satisfies(row -> assertThat(row.getQuantity()).isEqualTo(BigInteger.valueOf(20)));
        //tx_index orders same-slot rows, so it is written on insert and on update
        assertThat(rows).extracting(TxAssetEntity::getTxIndex).containsOnly(3);
    }

    /** A sub-transaction mints the token that its parent burns, in the same block and with the same tx_index. */
    @Test
    void mintOfASubTransactionAndBurnOfItsParent_areTwoRowsAndRollBackTogether() {
        var event = MintBurnEvent.builder()
                .metadata(EventMetadata.builder().slot(200L).block(20).blockTime(1000L).build())
                .txMintBurns(List.of(mint("child", 7), mint("parent", -5)))
                .build();
        var processor = new AssetMintBurnProcessor(assetStorage, published -> { });

        processor.handleAssetMintBurn(event);
        processor.handleAssetMintBurn(event);

        assertThat(repository.findAll())
                .extracting(TxAssetEntity::getTxHash, TxAssetEntity::getTxIndex, TxAssetEntity::getMintType,
                        row -> row.getQuantity().intValue())
                .containsExactlyInAnyOrder(tuple("child", 3, MintType.MINT, 7), tuple("parent", 3, MintType.BURN, -5));
        assertThat(repository.getSupplyByUnit(POLICY + "6100")).contains(BigInteger.TWO);

        assetStorage.deleteBySlotGreaterThan(199);
        assertThat(repository.findAll()).isEmpty();
    }

    private static TxMintBurn mint(String txHash, long quantity) {
        return TxMintBurn.builder().txHash(txHash).txIndex(3)
                .amounts(List.of(Amount.builder().unit(POLICY + "6100").policyId(POLICY).assetName("a")
                        .assetNameBytes(new byte[]{0x61, 0}).quantity(BigInteger.valueOf(quantity)).build()))
                .build();
    }

    private TxAsset txAsset(String assetName, String unit, long quantity, int txIndex) {
        return TxAsset.builder()
                .slot(10707576L)
                .txHash(TX_HASH)
                .policy(POLICY)
                .assetName(assetName)
                .unit(unit)
                .quantity(BigInteger.valueOf(quantity))
                .mintType(MintType.MINT)
                .txIndex(txIndex)
                .blockNumber(179428L)
                .blockTime(1666390776L)
                .build();
    }

    @TestConfiguration
    static class JooqTestConfig {
        @Bean
        DefaultConfigurationCustomizer jooqSettings() {
            return configuration -> configuration.settings()
                    .withRenderQuotedNames(RenderQuotedNames.NEVER);
        }
    }
}
