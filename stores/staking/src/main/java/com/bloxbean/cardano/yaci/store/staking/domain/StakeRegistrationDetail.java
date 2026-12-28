package com.bloxbean.cardano.yaci.store.staking.domain;

import com.bloxbean.cardano.yaci.core.model.CredentialType;
import com.bloxbean.cardano.yaci.core.model.certs.CertificateType;
import com.bloxbean.cardano.yaci.store.common.domain.BlockAwareDomain;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.math.BigInteger;

@Data
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder(toBuilder = true)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class StakeRegistrationDetail extends BlockAwareDomain {
    private String credential;
    private CredentialType credentialType;
    private String address;
    private String txHash;
    private int certIndex;
    private int txIndex;

    /** Position in the order the ledger applies the block. A sub-transaction comes before its parent. */
    @JsonIgnore
    private Integer ledgerTxIndex;
    private CertificateType type;
    private BigInteger deposit;
    private int epoch;
    private long slot;
    private String blockHash;
}
