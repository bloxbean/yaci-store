package com.bloxbean.cardano.yaci.store.governancerules.util;

import com.bloxbean.cardano.yaci.core.model.Credential;
import com.bloxbean.cardano.yaci.core.model.certs.StakeCredType;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.actions.UpdateCommittee;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static com.bloxbean.cardano.yaci.store.governancerules.util.GovernanceActionUtil.isPrevActionAsExpected;
import static com.bloxbean.cardano.yaci.store.governancerules.util.GovernanceActionUtil.isValidCommitteeTerm;

class GovernanceActionUtilTest {
    private final GovActionId parent = new GovActionId("11".repeat(32), 0);

    @ParameterizedTest
    @EnumSource(value = GovActionType.class, names = {"TREASURY_WITHDRAWALS_ACTION", "INFO_ACTION"},
            mode = EnumSource.Mode.EXCLUDE)
    void requiresExactOptionalParentMatch(GovActionType type) {
        assertThat(isPrevActionAsExpected(type, null, null)).isTrue();
        assertThat(isPrevActionAsExpected(type, parent, null)).isFalse();
        assertThat(isPrevActionAsExpected(type, null, parent)).isFalse();
        assertThat(isPrevActionAsExpected(type, new GovActionId("11".repeat(32), 0), parent)).isTrue();
        assertThat(isPrevActionAsExpected(type, new GovActionId("22".repeat(32), 0), parent)).isFalse();
        assertThat(isPrevActionAsExpected(type, new GovActionId("11".repeat(32), 1), parent)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = GovActionType.class, names = {"TREASURY_WITHDRAWALS_ACTION", "INFO_ACTION"})
    void actionsWithoutGovernancePurposeDoNotRequireParentMatch(GovActionType type) {
        assertThat(isPrevActionAsExpected(type, null, null)).isTrue();
        assertThat(isPrevActionAsExpected(type, parent, null)).isTrue();
        assertThat(isPrevActionAsExpected(type, null, parent)).isTrue();
        assertThat(isPrevActionAsExpected(type, new GovActionId("22".repeat(32), 1), parent)).isTrue();
    }

    @Test
    void committeeTermAboveLongMaxIsNotValid() {
        Credential member = new Credential(StakeCredType.ADDR_KEYHASH, "aa".repeat(28));
        // uint64 term 2^64 - 1 arrives as -1L
        assertThat(isValidCommitteeTerm(updateCommittee(member, -1L), 73, 100)).isFalse();
        assertThat(isValidCommitteeTerm(updateCommittee(member, 173L), 73, 100)).isTrue();
        assertThat(isValidCommitteeTerm(updateCommittee(member, 174L), 73, 100)).isFalse();
    }

    private static UpdateCommittee updateCommittee(Credential member, long term) {
        return new UpdateCommittee(null, Set.of(), Map.of(member, term), null);
    }
}
