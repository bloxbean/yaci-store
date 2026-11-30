package com.bloxbean.cardano.yaci.store.blockfrost.transaction.storage.impl;

import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionStorageReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.DSLContext;
import org.jooq.JSON;
import org.jooq.Record1;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.SQLException;

import static com.bloxbean.cardano.yaci.store.epoch.jooq.Tables.EPOCH_PARAM;
import static com.bloxbean.cardano.yaci.store.transaction.jooq.Tables.TRANSACTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class BFTransactionStorageReaderImplRedeemerPricesTest {

    private static final DSLContext CTX = DSL.using(SQLDialect.POSTGRES);
    private static final String TX_HASH = "b820c2ea1c721a55bf127f33dffe2ca81b68f6205430779c408aa5111b395335";

    /** Answers the tx epoch query with 90; the epoch_param query with {@code params}, or fails it when null. */
    private static BFTransactionStorageReaderImpl reader(String params) {
        DSLContext dsl = DSL.using(new MockConnection(ctx -> {
            if (ctx.sql().contains("epoch_param")) {
                if (params == null)
                    throw new SQLException("canceling statement due to lock timeout", "55P03");
                Result<Record1<JSON>> result = CTX.newResult(EPOCH_PARAM.PARAMS);
                result.add(CTX.newRecord(EPOCH_PARAM.PARAMS).values(JSON.valueOf(params)));
                return new MockResult[]{new MockResult(1, result)};
            }
            Result<Record1<Integer>> result = CTX.newResult(TRANSACTION.EPOCH);
            result.add(CTX.newRecord(TRANSACTION.EPOCH).values(90));
            return new MockResult[]{new MockResult(1, result)};
        }), SQLDialect.POSTGRES);
        return new BFTransactionStorageReaderImpl(dsl, mock(TransactionStorageReader.class), new ObjectMapper());
    }

    @Test
    void storedPrices_areReturned() {
        var prices = reader("{\"price_mem\": {\"numerator\": 577, \"denominator\": 10000}, " +
                "\"price_step\": {\"numerator\": 721, \"denominator\": 10000000}}").findRedeemerPrices(TX_HASH);

        assertThat(prices).hasValueSatisfying(p -> {
            assertThat(p.getPriceMem()).isEqualByComparingTo(new BigDecimal("0.0577"));
            assertThat(p.getPriceStep()).isEqualByComparingTo(new BigDecimal("0.0000721"));
        });
    }

    @Test
    void epochParamQueryFails_propagates() {
        assertThatThrownBy(() -> reader(null).findRedeemerPrices(TX_HASH)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void unparseableStoredParams_giveNoPrices() {
        assertThat(reader("{not json").findRedeemerPrices(TX_HASH)).isEmpty();
    }
}
