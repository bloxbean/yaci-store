package com.bloxbean.cardano.yaci.store.blockfrost.address.service;

import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.blockfrost.address.storage.BFAddressStorageReader;
import com.bloxbean.cardano.yaci.store.blockfrost.address.storage.impl.model.BFAddressTotal;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.domain.Utxo;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.utxo.storage.UtxoStorageReader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class BFAddressServiceTest {

    private static final String ADDRESS = "addr_test1vrxyxhvkzfu4j328whrs8n2xwn4aql6tms26kpmtun6hq7qm9u055";
    private static final String MAINNET_ADDRESS = "addr1qx2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3n0d3vllmyqwsx5wktcd8cc3sq835lu7drv2xwl2wywfgse35a3x";
    private static final String STAKE_ADDRESS = "stake1u9ylzsgxaa6xctf4juup682ar3juj85n8tx3hthnljg47zctvm3rc";
    private static final String STAKE_TEST_ADDRESS = "stake_test1uqfu74w3wh4gfzu8m6e7j987h4lq9r3t7ef5gaw497uu85qsqfy27";
    private static final String BYRON_ADDRESS = "Ae2tdPwUPEZFRbyhz3cpfC2CumGzNkFBN2L42rcUc2yjQpEkxDbkPodpMAi";

    private BFAddressStorageReader reader;
    private StoreProperties storeProperties;
    private BFAddressService service;

    private final List<Consumer<String>> endpoints = List.of(
            a -> service.getAddressInfo(a),
            a -> service.getAddressTotal(a),
            a -> service.getAddressUtxos(a, 0, 10, Order.asc),
            a -> service.getAddressUtxosForAsset(a, "lovelace", 0, 10, Order.asc),
            a -> service.getAddressTransactions(a, 0, 10, Order.asc, null, null),
            a -> service.getAddressTxs(a, 0, 10, Order.asc));

    @BeforeEach
    void setUp() {
        reader = mock(BFAddressStorageReader.class);
        storeProperties = new StoreProperties();
        service = new BFAddressService(mock(UtxoStorageReader.class), reader, mock(AccountStoreProperties.class), storeProperties, false);
    }

    @Test
    void malformedAddress_returns400WithoutQuerying() {
        endpoints.forEach(endpoint -> assertStatus(() -> endpoint.accept("not_an_address"), HttpStatus.BAD_REQUEST));
        verifyNoInteractions(reader);
    }

    @Test
    void mainnetAddressOnTestnet_returns400WithoutQuerying() {
        endpoints.forEach(endpoint -> assertStatus(() -> endpoint.accept(MAINNET_ADDRESS), HttpStatus.BAD_REQUEST));
        verifyNoInteractions(reader);
    }

    @Test
    void testnetAddressOnMainnet_returns400WithoutQuerying() {
        storeProperties.setMainnet(true);

        endpoints.forEach(endpoint -> assertStatus(() -> endpoint.accept(ADDRESS), HttpStatus.BAD_REQUEST));
        verifyNoInteractions(reader);
    }

    @Test
    void stakeAddress_returns400WithoutQuerying() {
        endpoints.forEach(endpoint -> assertStatus(() -> endpoint.accept(STAKE_TEST_ADDRESS), HttpStatus.BAD_REQUEST));

        storeProperties.setMainnet(true);
        endpoints.forEach(endpoint -> assertStatus(() -> endpoint.accept(STAKE_ADDRESS), HttpStatus.BAD_REQUEST));
        verifyNoInteractions(reader);
    }

    @Test
    void mainnetAddressOnMainnet_isServed() {
        storeProperties.setMainnet(true);
        when(reader.addressExists(MAINNET_ADDRESS)).thenReturn(true);

        assertThat(service.getAddressInfo(MAINNET_ADDRESS).getAddress()).isEqualTo(MAINNET_ADDRESS);
    }

    @Test
    void unusedAddress_returns404() {
        when(reader.addressExists(ADDRESS)).thenReturn(false);

        endpoints.forEach(endpoint -> assertStatus(() -> endpoint.accept(ADDRESS), HttpStatus.NOT_FOUND));
    }

    @Test
    void usedAddress_isServed() {
        when(reader.addressExists(ADDRESS)).thenReturn(true);
        when(reader.getAddressTotal(ADDRESS)).thenReturn(new BFAddressTotal(Map.of(), Map.of(), 0L));

        endpoints.forEach(endpoint -> endpoint.accept(ADDRESS));
        assertThat(service.getAddressInfo(ADDRESS).getAddress()).isEqualTo(ADDRESS);
    }

    @Test
    void byronAddress_isValid() {
        when(reader.addressExists(BYRON_ADDRESS)).thenReturn(true);

        assertThat(service.getAddressInfo(BYRON_ADDRESS).getAddress()).isEqualTo(BYRON_ADDRESS);
    }

    @Test
    void currentBalanceFlagWithoutAggregation_sumsUnspentUtxos() {
        AccountStoreProperties props = new AccountStoreProperties();
        props.setCurrentBalanceEnabled(true);
        service = new BFAddressService(mock(UtxoStorageReader.class), reader, props, storeProperties, false);
        when(reader.addressExists(ADDRESS)).thenReturn(true);
        when(reader.findUnspentAddressBalanceByUnit(ADDRESS)).thenReturn(Map.of("lovelace", BigInteger.valueOf(5_000_000)));

        var dto = service.getAddressInfo(ADDRESS);

        assertThat(dto.getAmount()).extracting(Utxo.Amount::getQuantity).containsExactly(BigInteger.valueOf(5_000_000));
        verify(reader, never()).findCurrentAddressBalanceByUnit(any());
    }

    @Test
    void currentBalanceMaintained_readsCurrentBalanceTable() {
        service = new BFAddressService(mock(UtxoStorageReader.class), reader, currentBalanceProps(), storeProperties, true);
        when(reader.addressExists(ADDRESS)).thenReturn(true);
        when(reader.findCurrentAddressBalanceByUnit(ADDRESS)).thenReturn(Map.of("lovelace", BigInteger.TEN));

        assertThat(service.getAddressInfo(ADDRESS).getAmount()).extracting(Utxo.Amount::getQuantity)
                .containsExactly(BigInteger.TEN);
        verify(reader, never()).findUnspentAddressBalanceByUnit(any());
    }

    @Test
    void currentBalanceMaintained_needsEveryWriterCondition() {
        assertThat(BFAddressService.isCurrentBalanceMaintained(currentBalanceProps(), true)).isTrue();
        assertThat(BFAddressService.isCurrentBalanceMaintained(currentBalanceProps(), false)).isFalse();

        List<Consumer<AccountStoreProperties>> switchOffs = List.of(
                p -> p.setBalanceAggregationEnabled(false),
                p -> p.setAddressBalanceEnabled(false),
                p -> p.setCurrentBalanceEnabled(false),
                p -> p.setContentAwareRollback(false));
        for (Consumer<AccountStoreProperties> switchOff : switchOffs) {
            AccountStoreProperties props = currentBalanceProps();
            switchOff.accept(props);
            assertThat(BFAddressService.isCurrentBalanceMaintained(props, true)).isFalse();
        }
    }

    private static AccountStoreProperties currentBalanceProps() {
        AccountStoreProperties props = new AccountStoreProperties();
        props.setBalanceAggregationEnabled(true);
        props.setAddressBalanceEnabled(true);
        props.setCurrentBalanceEnabled(true);
        props.setContentAwareRollback(true);
        return props;
    }

    private void assertStatus(Runnable call, HttpStatus status) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(status));
    }
}
