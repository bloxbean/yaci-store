package com.bloxbean.cardano.yaci.store.events;

import com.bloxbean.cardano.yaci.store.events.domain.TxCertificates;
import com.bloxbean.cardano.yaci.store.events.domain.TxGovernance;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The certificate and governance events are also read from another instance's publisher, as JSON. */
class LedgerTxIndexTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void isTheTxIndexInAnEventFromAnOlderPublisher() throws Exception {
        assertThat(mapper.readValue("{\"txHash\":\"a\",\"txIndex\":3}", TxCertificates.class).getLedgerTxIndex()).isEqualTo(3);
        assertThat(mapper.readValue("{\"txHash\":\"a\",\"txIndex\":3}", TxGovernance.class).getLedgerTxIndex()).isEqualTo(3);
    }

    @Test
    void survivesSerialization() throws Exception {
        var certificates = TxCertificates.builder().txHash("a").txIndex(3).ledgerTxIndex(5).build();
        var governance = TxGovernance.builder().txHash("a").txIndex(3).ledgerTxIndex(5).build();

        assertThat(mapper.readValue(mapper.writeValueAsString(certificates), TxCertificates.class).getLedgerTxIndex()).isEqualTo(5);
        assertThat(mapper.readValue(mapper.writeValueAsString(governance), TxGovernance.class).getLedgerTxIndex()).isEqualTo(5);
    }
}
