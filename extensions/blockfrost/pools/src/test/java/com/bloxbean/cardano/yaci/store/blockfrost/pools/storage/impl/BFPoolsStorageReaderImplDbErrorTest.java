package com.bloxbean.cardano.yaci.store.blockfrost.pools.storage.impl;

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

import java.math.BigInteger;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A failed circulation query must reach the Blockfrost exception handler (500) instead of silently switching
 * live_saturation to another denominator.
 */
class BFPoolsStorageReaderImplDbErrorTest {

    private static final String POOL = "f3e0e5c79aca2a3e46640ed57d2a649c7e9c32ce7574111053f7d4e7";
    private static final DSLContext CTX = DSL.using(SQLDialect.POSTGRES);
    private static final Field<Integer> GLOBAL = DSL.field(DSL.name("global_latest_epoch"), Integer.class);
    private static final Field<Integer> POOL_LATEST = DSL.field(DSL.name("pool_latest_epoch"), Integer.class);
    private static final Field<BigInteger> TOTAL = DSL.field(DSL.name("total"), BigInteger.class);
    private static final Field<BigInteger> ACTIVE_STAKE = DSL.field(DSL.name("active_stake"), BigInteger.class);
    private static final Field<BigInteger> LIVE_STAKE = DSL.field(DSL.name("live_stake"), BigInteger.class);
    private static final Field<Integer> LIVE_DELEGATORS = DSL.field(DSL.name("live_delegators"), Integer.class);
    private static final Field<BigInteger> CIRCULATION = DSL.field(DSL.name("circulation"), BigInteger.class);

    /** A pool in the latest snapshot; the adapot query fails or returns {@code circulation}. */
    private static BFPoolsStorageReaderImpl reader(boolean adapotFails, BigInteger circulation) {
        DSLContext dsl = DSL.using(new MockConnection(ctx -> {
            String sql = ctx.sql();
            if (sql.contains("from \"adapot\"")) {
                if (adapotFails)
                    throw new SQLException("canceling statement due to lock timeout", "55P03");
                return answer(List.of(CIRCULATION), circulation);
            }
            if (sql.contains("as \"global_latest_epoch\""))
                return answer(List.of(GLOBAL, POOL_LATEST), 700, 700);
            if (sql.contains("adapot_jobs") || sql.contains("epoch_param"))
                return answer(List.of(GLOBAL));
            return answer(List.of(TOTAL, ACTIVE_STAKE, LIVE_STAKE, LIVE_DELEGATORS), BigInteger.TEN, BigInteger.TEN, BigInteger.TEN, 1);
        }), SQLDialect.POSTGRES);
        return new BFPoolsStorageReaderImpl(dsl, new ObjectMapper());
    }

    @Test
    void circulationQueryFails_propagates() {
        assertThatThrownBy(() -> reader(true, null).getPoolStakeInfo(POOL)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void circulation_isRead() {
        assertThat(reader(false, BigInteger.valueOf(35_000_000_000_000_000L)).getPoolStakeInfo(POOL))
                .hasValueSatisfying(info -> assertThat(info.circulationSupply())
                        .isEqualTo(BigInteger.valueOf(35_000_000_000_000_000L)));
    }

    private static MockResult[] answer(List<Field<?>> fields, Object... values) {
        Result<Record> result = CTX.newResult(fields);
        if (values.length > 0) {
            Record r = CTX.newRecord(fields);
            r.fromArray(values);
            result.add(r);
        }
        return new MockResult[]{new MockResult(result.size(), result)};
    }
}
