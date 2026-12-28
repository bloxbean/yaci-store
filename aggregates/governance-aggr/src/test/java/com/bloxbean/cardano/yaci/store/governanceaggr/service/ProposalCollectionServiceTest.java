package com.bloxbean.cardano.yaci.store.governanceaggr.service;

import com.bloxbean.cardano.yaci.store.common.domain.ProtocolParams;
import com.bloxbean.cardano.yaci.store.epoch.domain.EpochParam;
import com.bloxbean.cardano.yaci.store.epoch.storage.EpochParamStorage;
import com.bloxbean.cardano.yaci.store.common.domain.GovActionProposal;
import com.bloxbean.cardano.yaci.store.governancerules.api.ProposalContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProposalCollectionServiceTest {

    @Test
    void theContextsOfASubTransactionAndItsParentHaveTheirLedgerPosition() {
        var epochParamStorage = mock(EpochParamStorage.class);
        when(epochParamStorage.getProtocolParams(100)).thenReturn(Optional.of(EpochParam.builder()
                .params(ProtocolParams.builder().govActionLifetime(6).build()).build()));
        var service = new ProposalCollectionService(null, null, epochParamStorage, null);

        var contexts = service.createProposalContexts(List.of(proposal("child", 0), proposal("parent", 1)), Map.of());

        assertThat(contexts).extracting(ProposalContext::getTxIndex).containsExactly(0, 1);
    }

    private GovActionProposal proposal(String txHash, int ledgerTxIndex) {
        return GovActionProposal.builder().txHash(txHash).index(0).txIndex(0).ledgerTxIndex(ledgerTxIndex).epoch(100).slot(5_000L).build();
    }
}
