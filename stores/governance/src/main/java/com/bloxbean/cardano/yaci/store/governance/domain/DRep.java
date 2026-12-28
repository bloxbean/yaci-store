package com.bloxbean.cardano.yaci.store.governance.domain;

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
@SuperBuilder
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class DRep extends BlockAwareDomain {
    private String drepId;
    private String drepHash;
    private String txHash;
    private Integer certIndex;
    private Integer txIndex;

    /** Position in the order the ledger applies the block. A sub-transaction comes before its parent. */
    @JsonIgnore
    private Integer ledgerTxIndex;
    private CertificateType certType;
    private DRepStatus status;
    private BigInteger deposit;
    private Integer epoch;
    private Long registrationSlot;
    private Long slot;
    private String blockHash;
}
