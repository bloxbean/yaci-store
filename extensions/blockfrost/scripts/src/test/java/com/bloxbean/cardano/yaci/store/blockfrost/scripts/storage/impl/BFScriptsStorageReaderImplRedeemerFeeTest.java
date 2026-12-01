package com.bloxbean.cardano.yaci.store.blockfrost.scripts.storage.impl;

import com.bloxbean.cardano.yaci.store.blockfrost.scripts.storage.impl.model.BFScriptRedeemer;
import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSON;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static com.bloxbean.cardano.yaci.store.script.jooq.Tables.TRANSACTION_SCRIPTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BFScriptsStorageReaderImplRedeemerFeeTest {

    private static final DSLContext CTX = DSL.using(SQLDialect.POSTGRES);
    private static final String SCRIPT_HASH = "93374560a247053633443d16023a52b40dc4d2fda10f95801569a688";
    private static final String PRICES = "{\"price_mem\": {\"numerator\": 577, \"denominator\": 10000}, " +
            "\"price_step\": {\"numerator\": 721, \"denominator\": 10000000}}";

    /** Answers epoch_param with {@code params} (fails the query when null) and one redeemer of 1000 mem / 1M steps. */
    private static BFScriptsStorageReaderImpl reader(String params) {
        DSLContext dsl = DSL.using(new MockConnection(ctx -> {
            if (ctx.sql().contains("epoch_param")) {
                if (params == null)
                    throw new SQLException("canceling statement due to lock timeout", "55P03");
                Field<JSON> paramsField = DSL.field(DSL.name("params"), SQLDataType.JSON);
                Result<Record> result = CTX.newResult(List.of(paramsField));
                Record r = CTX.newRecord(List.of(paramsField));
                r.set(paramsField, JSON.valueOf(params));
                result.add(r);
                return new MockResult[]{new MockResult(1, result)};
            }
            List<Field<?>> fields = List.of(TRANSACTION_SCRIPTS.TX_HASH, TRANSACTION_SCRIPTS.REDEEMER_INDEX,
                    TRANSACTION_SCRIPTS.PURPOSE, TRANSACTION_SCRIPTS.UNIT_MEM, TRANSACTION_SCRIPTS.UNIT_STEPS,
                    TRANSACTION_SCRIPTS.REDEEMER_DATAHASH, TRANSACTION_SCRIPTS.DATUM_HASH);
            Result<Record> result = CTX.newResult(fields);
            Record r = CTX.newRecord(fields);
            r.set(TRANSACTION_SCRIPTS.TX_HASH, "1c7587cf72b9aa2e471d1f8f44838aed7ab650ffb7038bd066464e786216fca3");
            r.set(TRANSACTION_SCRIPTS.PURPOSE, "Spend");
            r.set(TRANSACTION_SCRIPTS.UNIT_MEM, 1000L);
            r.set(TRANSACTION_SCRIPTS.UNIT_STEPS, 1_000_000L);
            result.add(r);
            return new MockResult[]{new MockResult(1, result)};
        }), SQLDialect.POSTGRES);
        return new BFScriptsStorageReaderImpl(dsl, new ObjectMapper());
    }

    @Test
    void fee_usesStoredPrices() {
        List<BFScriptRedeemer> redeemers = reader(PRICES).getScriptRedeemers(SCRIPT_HASH, 0, 10, Order.asc);

        // ceil(1000 * 0.0577 + 1_000_000 * 0.0000721) = ceil(129.8)
        assertThat(redeemers).extracting(BFScriptRedeemer::fee).containsExactly("130");
    }

    @Test
    void epochParamQueryFails_propagates() {
        assertThatThrownBy(() -> reader(null).getScriptRedeemers(SCRIPT_HASH, 0, 10, Order.asc))
                .isInstanceOf(DataAccessException.class);
    }
}
