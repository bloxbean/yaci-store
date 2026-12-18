package com.bloxbean.cardano.yaci.store.epochaggr.processor;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.epochaggr.service.EpochService;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class EpochProcessorTest {
    @Mock
    private EpochService epochService;
    @Mock
    private StoreProperties storeProperties;

    @InjectMocks
    private EpochProcessor epochProcessor;

    @Test
    void testScheduleEpochDataAggregation() {
        epochProcessor.scheduleEpochDataAggregation();
        Mockito.verify(epochService).aggregateData();
    }

    /** With Spring AOT, @ReadOnly(false) is evaluated at build time, so the processor can exist in read-only mode. */
    @Test
    void testScheduleEpochDataAggregation_inReadOnlyMode_shouldNotAggregate() {
        Mockito.when(storeProperties.isReadOnlyMode()).thenReturn(true);

        epochProcessor.scheduleEpochDataAggregation();

        Mockito.verifyNoInteractions(epochService);
    }

    @Test
    void givenBlockHeaderEvent_whenCurrentEpochIsPreEpoch_shouldReturn() {
        ReflectionTestUtils.setField(epochProcessor, "prevEpoch", 100);
        epochProcessor.handleCommitEvent(CommitEvent.builder()
                .metadata(EventMetadata.builder()
                        .epochNumber(100)
                        .build())
                .build());

        Mockito.verify(epochService, Mockito.never()).aggregateData();
    }

    @Test
    void givenBlockHeaderEvent_ShouldAggregateEpochData() {
        epochProcessor.handleCommitEvent(CommitEvent.builder()
                .metadata(EventMetadata.builder()
                        .epochNumber(100)
                        .build())
                .build());

        Mockito.verify(epochService).aggregateData();
    }
}
