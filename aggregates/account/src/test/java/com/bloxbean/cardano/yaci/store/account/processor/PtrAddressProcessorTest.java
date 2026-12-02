package com.bloxbean.cardano.yaci.store.account.processor;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.account.domain.StakeAddressBalance;
import com.bloxbean.cardano.yaci.store.account.storage.AccountBalanceStorage;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.core.configuration.EpochConfig;
import com.bloxbean.cardano.yaci.store.core.configuration.GenesisConfig;
import com.bloxbean.cardano.yaci.store.core.domain.CardanoEra;
import com.bloxbean.cardano.yaci.store.core.service.EraService;
import com.bloxbean.cardano.yaci.store.core.storage.api.EraStorage;
import com.bloxbean.cardano.yaci.store.events.internal.PreEpochTransitionEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.PtrAddress;
import com.bloxbean.cardano.yaci.store.utxo.storage.AddressStorage;
import com.bloxbean.cardano.yaci.store.utxo.storage.UtxoStorageReader;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PtrAddressProcessorTest {
    private static final long MAINNET_MAGIC = 764824073L;
    private static final long LAST_BABBAGE_SLOT = 133_660_799L;

    @Test
    void conwayAdjustmentUsesTheTimeOfItsSlot() {
        var balanceStorage = mock(AccountBalanceStorage.class);
        var addressStorage = mock(AddressStorage.class);
        var utxoReader = mock(UtxoStorageReader.class);

        when(addressStorage.findPtrAddresses()).thenReturn(List.of(new PtrAddress("ptr", "stake")));
        when(balanceStorage.getStakeAddressBalance("stake", LAST_BABBAGE_SLOT))
                .thenReturn(Optional.of(StakeAddressBalance.builder()
                        .address("stake").quantity(BigInteger.valueOf(500)).build()));
        when(utxoReader.findUtxoByAddress("ptr", 0, 50, Order.desc))
                .thenReturn(List.of(AddressUtxo.builder().lovelaceAmount(BigInteger.valueOf(100)).build()));

        var accountProperties = new AccountStoreProperties();
        accountProperties.setStakeAddressBalanceEnabled(true);

        new PtrAddressProcessor(balanceStorage, addressStorage, utxoReader, mainnetEraService(), accountProperties)
                .handlePtrAddressRemovalOnConwayEra(PreEpochTransitionEvent.builder()
                        .previousEpoch(506).epoch(507)
                        .previousEra(Era.Babbage).era(Era.Conway)
                        .build());

        verify(balanceStorage).saveStakeAddressBalances(argThat(balances -> {
            assertThat(balances).singleElement().satisfies(balance -> {
                assertThat(balance.getSlot()).isEqualTo(LAST_BABBAGE_SLOT);
                assertThat(balance.getEpoch()).isEqualTo(506);
                assertThat(balance.getQuantity()).isEqualTo(400);
                assertThat(balance.getBlockNumber()).isNull();
                assertThat(balance.getBlockTime()).isEqualTo(1725227090L);
            });
            return true;
        }));
    }

    private EraService mainnetEraService() {
        var storeProperties = new StoreProperties();
        storeProperties.setProtocolMagic(MAINNET_MAGIC);
        var genesisConfig = new GenesisConfig(storeProperties, null, null);

        var eraStorage = mock(EraStorage.class);
        when(eraStorage.findFirstNonByronEra()).thenReturn(Optional.of(
                CardanoEra.builder().era(Era.Shelley).startSlot(4_492_800L).build()));

        return new EraService(eraStorage, null, new EpochConfig(genesisConfig), genesisConfig, storeProperties);
    }
}
