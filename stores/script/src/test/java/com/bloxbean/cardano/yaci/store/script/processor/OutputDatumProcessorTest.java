package com.bloxbean.cardano.yaci.store.script.processor;

import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.script.domain.Datum;
import com.bloxbean.cardano.yaci.store.script.storage.DatumStorage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Collection;
import java.util.List;

import static com.bloxbean.cardano.yaci.store.script.helper.ScriptUtil.getDatumHash;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OutputDatumProcessorTest {
    private static final String DATUM = "d87980";

    private final DatumStorage datums = mock(DatumStorage.class);
    private final OutputDatumProcessor processor = new OutputDatumProcessor(datums, mock(ApplicationEventPublisher.class));

    @Test
    void inlineDatumIsSavedWhenALaterOutputCarriesOnlyItsHash() {
        process(inline(DATUM), hashOnly(getDatumHash(DATUM)));
        assertSaved();
    }

    @Test
    void inlineDatumIsSavedWhenAnEarlierOutputCarriesOnlyItsHash() {
        process(hashOnly(getDatumHash(DATUM)), inline(DATUM));
        assertSaved();
    }

    @SuppressWarnings("unchecked")
    private void assertSaved() {
        ArgumentCaptor<Collection<Datum>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(datums).saveAll(captor.capture());
        assertThat(captor.getValue()).extracting(Datum::getHash).containsExactly(getDatumHash(DATUM));
        assertThat(captor.getValue()).extracting(Datum::getDatum).containsExactly(DATUM);
    }

    private void process(TransactionOutput... outputs) {
        var transaction = mock(Transaction.class, RETURNS_DEEP_STUBS);
        when(transaction.isInvalid()).thenReturn(false);
        when(transaction.getTxHash()).thenReturn("aa".repeat(32));
        when(transaction.getBody()).thenReturn(TransactionBody.builder().outputs(List.of(outputs)).build());
        when(transaction.getWitnesses().getDatums()).thenReturn(List.of());
        processor.handleOutputDatumInTransaction(TransactionEvent.builder()
                .metadata(EventMetadata.builder().slot(100).block(10).build())
                .transactions(List.of(transaction)).build());
    }

    private static TransactionOutput inline(String datum) {
        return TransactionOutput.builder().address("addr_test").inlineDatum(datum).build();
    }

    private static TransactionOutput hashOnly(String datumHash) {
        return TransactionOutput.builder().address("addr_test").datumHash(datumHash).build();
    }
}
