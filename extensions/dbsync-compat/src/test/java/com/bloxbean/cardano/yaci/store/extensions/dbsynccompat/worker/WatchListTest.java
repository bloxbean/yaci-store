package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WatchListTest {

    private static final String POLICY = "ab".repeat(28);

    /** A blank entry (an empty list item, a stray comma in an environment variable) is no identifier. */
    @Test
    void blankEntriesAreDropped() {
        DbSyncCompatProperties clean = new DbSyncCompatProperties();
        clean.setWatchAddresses(List.of("addr_test1a"));
        clean.setWatchPolicies(List.of(POLICY));
        DbSyncCompatProperties withBlanks = new DbSyncCompatProperties();
        withBlanks.setWatchAddresses(List.of("", " addr_test1a ", "   "));
        withBlanks.setWatchPolicies(List.of(" ", POLICY.toUpperCase(), ""));

        WatchList list = WatchList.of(withBlanks);

        assertThat(list.addresses()).containsExactly("addr_test1a");
        assertThat(list.policies()).containsExactly(POLICY);
        assertThat(list.fingerprint()).isEqualTo(WatchList.of(clean).fingerprint());
    }
}
