package com.bloxbean.cardano.yaci.store.blockfrost.governance.storage.impl;

import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.function.Predicate;

import static com.bloxbean.cardano.yaci.store.governance.jooq.Tables.GOV_ACTION_PROPOSAL;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A failed query behind a derived field (expired, expiration, ratified/enacted epochs) must reach the Blockfrost
 * exception handler (500) instead of leaving the field at a plausible default.
 */
class BFGovernanceStorageReaderImplDbErrorTest {

    private static final DSLContext CTX = DSL.using(SQLDialect.POSTGRES);
    private static final String KEY_DREP = "drep1ytj6kdexrv7kxcqd2ejkfpunwzh2qv02xyytpf4a3nh432shudd2f";
    private static final String KEY_DREP_HASH = "e5ab37261b3d63600d566564879370aea031ea3108b0a6bd8cef58aa";
    private static final String PROPOSAL_TX = "e61f151fcef9e99dff5c705f8d5de18891f8d1d92d69fef5ff608d2c29a7c133";

    /**
     * Fails the statements matching {@code failing} with PostgreSQL lock_not_available (not a timeout), answers
     * the drep list and proposal queries with one row, and every other query with no rows.
     */
    private static BFGovernanceStorageReaderImpl reader(Predicate<String> failing) {
        DSLContext dsl = DSL.using(new MockConnection(ctx -> {
            String sql = ctx.sql();
            if (failing.test(sql))
                throw new SQLException("canceling statement due to lock timeout", "55P03");
            if (sql.contains("all_dreps"))
                return answer(dRepRow());
            if (sql.contains("from \"gov_action_proposal\"") && !sql.contains("gov_action_proposal_status"))
                return answer(proposalRow());
            return answer(CTX.newResult(DSL.field(DSL.name("v"), Integer.class)));
        }), SQLDialect.POSTGRES);
        return new BFGovernanceStorageReaderImpl(dsl, new ObjectMapper());
    }

    @Test
    void findAllDReps_epochParamQueryFails_propagates() {
        var reader = reader(sql -> sql.contains("epoch_param"));

        assertThatThrownBy(() -> reader.findAllDReps(0, 10, Order.asc)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void findAllProposals_epochParamQueryFails_propagates() {
        var reader = reader(sql -> sql.contains("epoch_param"));

        assertThatThrownBy(() -> reader.findAllProposals(0, 10, Order.asc)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void findAllProposals_statusQueryFails_propagates() {
        var reader = reader(sql -> sql.contains("gov_action_proposal_status"));

        assertThatThrownBy(() -> reader.findAllProposals(0, 10, Order.asc)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void findAllProposals_currentEpochQueryFails_propagates() {
        var reader = reader(sql -> sql.contains("max(") && sql.contains("\"block\""));

        assertThatThrownBy(() -> reader.findAllProposals(0, 10, Order.asc)).isInstanceOf(DataAccessException.class);
    }

    private static MockResult[] answer(Result<? extends Record> result) {
        return new MockResult[]{new MockResult(result.size(), result)};
    }

    private static Result<Record> dRepRow() {
        List<Field<?>> fields = List.of(
                DSL.field(DSL.name("drep_hash"), String.class),
                DSL.field(DSL.name("drep_id"), String.class),
                DSL.field(DSL.name("status"), String.class),
                DSL.field(DSL.name("last_active_epoch"), Integer.class),
                DSL.field(DSL.name("drep_type"), String.class));
        Result<Record> result = CTX.newResult(fields);
        Record r = CTX.newRecord(fields);
        r.fromArray(KEY_DREP_HASH, KEY_DREP, "ACTIVE", 646, "ADDR_KEYHASH");
        result.add(r);
        return result;
    }

    private static Result<Record> proposalRow() {
        Result<Record> result = CTX.newResult(GOV_ACTION_PROPOSAL.fields());
        Record r = CTX.newRecord(GOV_ACTION_PROPOSAL.fields());
        r.set(GOV_ACTION_PROPOSAL.TX_HASH, PROPOSAL_TX);
        r.set(GOV_ACTION_PROPOSAL.IDX, 0);
        r.set(GOV_ACTION_PROPOSAL.EPOCH, 646);
        r.set(GOV_ACTION_PROPOSAL.TYPE, "INFO_ACTION");
        result.add(r);
        return result;
    }
}
