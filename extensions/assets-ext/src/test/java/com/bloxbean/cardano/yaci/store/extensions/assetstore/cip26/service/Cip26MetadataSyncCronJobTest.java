package com.bloxbean.cardano.yaci.store.extensions.assetstore.cip26.service;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Cip26MetadataSyncCronJobTest {
    private final Cip26MetadataSyncService syncService = mock(Cip26MetadataSyncService.class);
    private final StoreProperties storeProperties = mock(StoreProperties.class);
    private final Cip26MetadataSyncCronJob job = new Cip26MetadataSyncCronJob(syncService, storeProperties);

    @Test
    void synchronizesTheRegistry() {
        job.run();

        verify(syncService).synchronizeDatabase();
    }

    /**
     * With Spring AOT (a GraalVM native image), @ReadOnly(false) is evaluated at build time, so the job can exist in
     * read-only mode. It must not clone or pull the registry, or write to the database.
     */
    @Test
    void doesNothingInReadOnlyMode() {
        when(storeProperties.isReadOnlyMode()).thenReturn(true);

        job.run();

        verifyNoInteractions(syncService);
    }
}
