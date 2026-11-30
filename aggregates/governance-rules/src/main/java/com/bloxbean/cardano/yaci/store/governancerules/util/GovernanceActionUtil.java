package com.bloxbean.cardano.yaci.store.governancerules.util;


import com.bloxbean.cardano.yaci.core.model.Credential;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.actions.TreasuryWithdrawalsAction;
import com.bloxbean.cardano.yaci.core.model.governance.actions.UpdateCommittee;

import java.math.BigInteger;
import java.util.Map;
import java.util.Objects;

public class GovernanceActionUtil {

    private GovernanceActionUtil() {
    }

    /**
     * A proposal can only be enacted if the previously enacted proposal of the same kind has the GovActionID mentioned in the to be enacted proposal.
     * This method check that the previous governance action id specified in the proposal
     * does match the last one of the same purpose that was enacted
     *
     * @param govActionType
     * @param prevGovActionID
     * @param lastEnactedGovActionID
     * @return
     */
    public static boolean isPrevActionAsExpected(GovActionType govActionType,
                                                 GovActionId prevGovActionID,
                                                 GovActionId lastEnactedGovActionID) {
        if (govActionType == GovActionType.TREASURY_WITHDRAWALS_ACTION || govActionType == GovActionType.INFO_ACTION) {
            return true;
        }

        if (prevGovActionID == null || lastEnactedGovActionID == null) {
            return prevGovActionID == lastEnactedGovActionID;
        }

        return Objects.equals(lastEnactedGovActionID.getGov_action_index(), prevGovActionID.getGov_action_index())
                && Objects.equals(lastEnactedGovActionID.getTransactionId(), prevGovActionID.getTransactionId());
    }

    /**
     * Checks if the committee term specified in a governance action is valid.
     *
     * @param updateCommittee The update committee action
     * @param currentEpoch The current epoch
     * @param committeeMaxTermLength The maximum term length allowed for a committee member
     * @return {@code true} if the expiration of all new committee members is less than or equal to the maximum term.
     *         {@code false} otherwise.
     */
    public static boolean isValidCommitteeTerm(UpdateCommittee updateCommittee, Integer committeeMaxTermLength, Integer currentEpoch) {
        if (committeeMaxTermLength == null) {
            return true;
        }
        final Map<Credential, Long> newMembersAndTerms = updateCommittee.getNewMembersAndTerms();
        if (newMembersAndTerms != null) {
            // Terms are CBOR uint64 decoded into a long, so compare them unsigned.
            return newMembersAndTerms.values().stream().allMatch(term -> term != null
                    && Long.compareUnsigned(term, (long) currentEpoch + committeeMaxTermLength) <= 0);
        }

        return false;
    }

    /**
     * Checks if the withdrawal can be processed based on the given governance action and treasury amount.
     *
     * @param treasuryWithdrawalsAction The treasury withdrawals action
     * @param treasury The current treasury balance
     * @return {@code true} if the sum of all withdrawals does not exceed the treasury amount,
     *         {@code false} otherwise.
     */
    public static boolean withdrawalCanWithdraw(TreasuryWithdrawalsAction treasuryWithdrawalsAction, BigInteger treasury) {
        return totalWithdrawal(treasuryWithdrawalsAction).compareTo(treasury) <= 0;
    }

    /**
     * Sum of all withdrawals in the action; a missing withdrawal map counts as zero.
     */
    public static BigInteger totalWithdrawal(TreasuryWithdrawalsAction treasuryWithdrawalsAction) {
        final Map<String, BigInteger> withdrawals = treasuryWithdrawalsAction.getWithdrawals();
        if (withdrawals == null) {
            return BigInteger.ZERO;
        }

        BigInteger totalWithdrawal = BigInteger.ZERO;
        for (BigInteger withdrawalAmount : withdrawals.values()) {
            totalWithdrawal = totalWithdrawal.add(withdrawalAmount);
        }

        return totalWithdrawal;
    }


    /**
     * Whether an accepted action delays acceptance of subsequent actions in the same epoch.
     * Mirrors ledger behaviour: Cardano.Ledger.Conway.Rules.Ratify.delayingAction
     * at cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:282.
     */
    public static boolean isDelayingAction(GovActionType govActionType) {
        return govActionType == GovActionType.HARD_FORK_INITIATION_ACTION
                || govActionType == GovActionType.NEW_CONSTITUTION
                || govActionType == GovActionType.UPDATE_COMMITTEE
                || govActionType == GovActionType.NO_CONFIDENCE;
    }

    /**
     * Priority used to sort actions for evaluation, aligned with
     * Cardano.Ledger.Conway.Governance.Internal.actionPriority
     * at cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:542.
     */
    public static int getActionPriority(GovActionType govActionType) {
        return switch (govActionType) {
            case NO_CONFIDENCE -> 0;
            case UPDATE_COMMITTEE -> 1;
            case NEW_CONSTITUTION -> 2;
            case HARD_FORK_INITIATION_ACTION -> 3;
            case PARAMETER_CHANGE_ACTION -> 4;
            case TREASURY_WITHDRAWALS_ACTION -> 5;
            case INFO_ACTION -> 6;
        };
    }
}
