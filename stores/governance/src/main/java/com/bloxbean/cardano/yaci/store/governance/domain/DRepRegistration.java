package com.bloxbean.cardano.yaci.store.governance.domain;

import com.bloxbean.cardano.yaci.core.model.certs.CertificateType;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredType;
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
@SuperBuilder
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class DRepRegistration extends BlockAwareDomain {

    private String txHash;

    private long certIndex;

    private int txIndex;

    /** Position in the order the ledger applies the block. A sub-transaction comes before its parent. */
    @JsonIgnore
    private Integer ledgerTxIndex;

    private CertificateType type;

    private Long slot;

    private BigInteger deposit;

    private String drepHash;

    private String drepId;

    private String anchorUrl;

    private String anchorHash;

    private StakeCredType credType;

    private Integer epoch;
}
