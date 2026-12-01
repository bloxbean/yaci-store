package com.bloxbean.cardano.yaci.store.blockfrost.address.service;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.AddressType;
import com.bloxbean.cardano.client.address.CredentialType;
import com.bloxbean.cardano.client.address.util.AddressUtil;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.blockfrost.address.dto.BFAddressDTO;
import com.bloxbean.cardano.yaci.store.blockfrost.address.dto.BFAddressTotalDTO;
import com.bloxbean.cardano.yaci.store.blockfrost.address.dto.BFAddressTransactionDTO;
import com.bloxbean.cardano.yaci.store.blockfrost.address.dto.BFAddressUtxoDTO;
import com.bloxbean.cardano.yaci.store.blockfrost.address.mapper.BFAddressUtxoMapper;
import com.bloxbean.cardano.yaci.store.blockfrost.address.storage.BFAddressStorageReader;
import com.bloxbean.cardano.yaci.store.blockfrost.address.storage.impl.model.BFAddressTotal;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Utxo;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.utxo.storage.UtxoStorageReader;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigInteger;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.bloxbean.cardano.yaci.core.util.Constants.LOVELACE;

@Service
@Slf4j
public class BFAddressService {

    private final UtxoStorageReader utxoStorageReader;
    private final BFAddressStorageReader bfAddressStorageReader;
    private final StoreProperties storeProperties;
    private final boolean currentBalanceMaintained;

    public BFAddressService(UtxoStorageReader utxoStorageReader,
                            BFAddressStorageReader bfAddressStorageReader,
                            AccountStoreProperties accountStoreProperties,
                            StoreProperties storeProperties,
                            @Value("${store.account.enabled:false}") boolean accountEnabled) {
        this.utxoStorageReader = utxoStorageReader;
        this.bfAddressStorageReader = bfAddressStorageReader;
        this.storeProperties = storeProperties;
        this.currentBalanceMaintained = isCurrentBalanceMaintained(accountStoreProperties, accountEnabled);
        if (accountStoreProperties.isCurrentBalanceEnabled() && !currentBalanceMaintained)
            log.warn("store.account.current-balance-enabled is set, but address_balance_current is not maintained " +
                    "(it also needs store.account.enabled, balance-aggregation-enabled, address-balance-enabled and " +
                    "content-aware-rollback). /addresses/{address} sums the unspent UTxOs instead.");
    }

    // AccountBalanceProcessor only writes address_balance_current when all of these are on
    static boolean isCurrentBalanceMaintained(AccountStoreProperties props, boolean accountEnabled) {
        return accountEnabled
                && props.isBalanceAggregationEnabled()
                && props.isAddressBalanceEnabled()
                && props.isCurrentBalanceEnabled()
                && props.isContentAwareRollback();
    }

    public BFAddressDTO getAddressInfo(String address) {
        requireAddress(address);
        Map<String, BigInteger> amountMap = currentBalanceMaintained
                ? bfAddressStorageReader.findCurrentAddressBalanceByUnit(address)
                : bfAddressStorageReader.findUnspentAddressBalanceByUnit(address);
        Map<String, BigInteger> normalized = normalizeUnits(amountMap);
        List<Utxo.Amount> aggregatedAmounts = toAmountList(normalized);

        String stakeAddress = null;
        String type = null;
        boolean isScript = false;

        try {
            Address addr = new Address(address);
            AddressType addressType = addr.getAddressType();

            if (addressType == AddressType.Base) {
                stakeAddress = AddressProvider.getStakeAddress(addr).getAddress();
            }

            type = mapAddressType(addressType);

            isScript = addr.getPaymentCredential()
                    .map(credential -> credential.getType() == CredentialType.Script)
                    .orElse(false);

        } catch (Exception e) {
            log.warn("Unable to parse address details for: {}", address, e);
        }

        return BFAddressDTO.builder()
                .address(address)
                .amount(aggregatedAmounts)
                .stakeAddress(stakeAddress)
                .type(type)
                .script(isScript)
                .build();
    }

    private String mapAddressType(AddressType addressType) {
        if (addressType == null) {
            return null;
        }
        if (addressType == AddressType.Byron) {
            return "byron";
        }
        return "shelley";
    }

    public List<BFAddressUtxoDTO> getAddressUtxos(@NonNull String address, int page, int count, Order order) {
        requireAddress(address);
        // Served by the blockfrost reader (not the utxo store) so UTXOs come back in Blockfrost-compatible
        // on-chain order (slot, tx_index, output_index); the utxo store cannot reference transaction.tx_index.
        List<AddressUtxo> addressUtxos = bfAddressStorageReader.findAddressUtxos(address, page, count, order);

        return addressUtxos.stream()
                .map(BFAddressUtxoMapper.INSTANCE::toBFAddressUtxoDTO)
                .collect(Collectors.toList());
    }

    public List<BFAddressUtxoDTO> getAddressUtxosForAsset(@NonNull String address, @NonNull String asset, int page, int count, Order order) {
        requireAddress(address);
        // See getAddressUtxos: routed through the blockfrost reader for Blockfrost-compatible on-chain ordering.
        List<AddressUtxo> addressUtxos = bfAddressStorageReader.findAddressUtxosForAsset(address, asset, page, count, order);

        return addressUtxos.stream()
                .map(BFAddressUtxoMapper.INSTANCE::toBFAddressUtxoDTO)
                .collect(Collectors.toList());
    }

    public List<BFAddressTransactionDTO> getAddressTransactions(@NonNull String address, int page, int count, Order order,
                                                                String from, String to) {
        requireAddress(address);
        return bfAddressStorageReader.findAddressTransactions(address, page, count, order, from, to);
    }

    public List<String> getAddressTxs(@NonNull String address, int page, int count, Order order) {
        requireAddress(address);
        return bfAddressStorageReader.findTxHashesByAddress(address, page, count, order);
    }

    public BFAddressTotalDTO getAddressTotal(@NonNull String address) {
        requireAddress(address);
        return toAddressTotalDto(address, bfAddressStorageReader.getAddressTotal(address));
    }

    private BFAddressTotalDTO toAddressTotalDto(String address, BFAddressTotal total) {
        Map<String, BigInteger> received = normalizeUnits(total.receivedSum());
        Map<String, BigInteger> sent = normalizeUnits(total.sentSum());

        return BFAddressTotalDTO.builder()
                .address(address)
                .receivedSum(toAmountList(received))
                .sentSum(toAmountList(sent))
                .txCount(total.txCount())
                .build();
    }

    private void requireAddress(String address) {
        if (!isValidAddress(address)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Invalid address for this network or malformed address format.");
        }
        if (!bfAddressStorageReader.addressExists(address)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "The requested component has not been found.");
        }
    }

    // AddressUtil.isValidAddress lets Base58/Bech32 decoding exceptions escape for malformed input.
    private boolean isValidAddress(String address) {
        try {
            return AddressUtil.isValidAddress(address) && isPaymentAddressOnConfiguredNetwork(address);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // Byron (Base58) addresses are not network-checked; Address(String) only parses Bech32.
    private boolean isPaymentAddressOnConfiguredNetwork(String address) {
        if (!address.startsWith("addr") && !address.startsWith("stake")) {
            return true;
        }
        Address addr = new Address(address);
        return addr.getAddressType() != AddressType.Reward
                && (addr.getNetwork().getNetworkId() == Networks.mainnet().getNetworkId()) == storeProperties.isMainnet();
    }

    private Map<String, BigInteger> normalizeUnits(Map<String, BigInteger> amountMap) {
        if (amountMap == null || amountMap.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, BigInteger> normalized = new HashMap<>();
        for (Map.Entry<String, BigInteger> entry : amountMap.entrySet()) {
            String unit = normalizeUnit(entry.getKey());
            normalized.merge(unit, entry.getValue(), BigInteger::add);
        }
        return normalized;
    }

    private List<Utxo.Amount> toAmountList(Map<String, BigInteger> amountMap) {
        if (amountMap == null || amountMap.isEmpty()) {
            return Collections.emptyList();
        }

        return amountMap.entrySet().stream()
                .sorted((e1, e2) -> {
                    String unit1 = e1.getKey();
                    String unit2 = e2.getKey();
                    if (LOVELACE.equals(unit1)) return -1;
                    if (LOVELACE.equals(unit2)) return 1;
                    return unit1.compareTo(unit2);
                })
                .map(entry -> Utxo.Amount.builder()
                        .unit(entry.getKey())
                        .quantity(entry.getValue())
                        .build())
                .collect(Collectors.toList());
    }

    private String normalizeUnit(String unit) {
        if (unit == null) {
            return null;
        }
        return unit.contains(".") ? unit.replace(".", "") : unit;
    }
}
