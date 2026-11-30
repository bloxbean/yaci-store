package com.bloxbean.cardano.yaci.store.blockfrost.account.storage.impl;

import com.bloxbean.cardano.yaci.store.common.model.Order;
import com.bloxbean.cardano.yaci.store.utxo.UtxoStoreProperties;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultConfiguration;
import org.jooq.impl.DefaultExecuteListenerProvider;
import org.jooq.tools.jdbc.MockConnection;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.jooq.ExceptionTranslatorExecuteListener;
import org.springframework.dao.DataAccessException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A failed query must reach the Blockfrost exception handler (500) instead of being answered as no data.
 */
class BFAccountStorageReaderImplDbErrorTest {

    private static final String STAKE_ADDRESS = "stake_test1upyxd0pgmepw5je3s7tekv0puwx33au8nsaq6y08f9yptecct8flv";

    // PostgreSQL lock_not_available (a database failure that is not a statement timeout), translated to Spring's
    // DataAccessException as Spring Boot does for the application's DSLContext
    private final BFAccountStorageReaderImpl reader = new BFAccountStorageReaderImpl(
            DSL.using(new DefaultConfiguration()
                    .set(new MockConnection(ctx -> {
                        throw new SQLException("canceling statement due to lock timeout", "55P03");
                    }))
                    .set(SQLDialect.POSTGRES)
                    .set(new DefaultExecuteListenerProvider(ExceptionTranslatorExecuteListener.DEFAULT))),
            UtxoStoreProperties.builder().build());

    @Test
    void findMIRs_propagatesDatabaseError() {
        assertThatThrownBy(() -> reader.findMIRs(STAKE_ADDRESS, 0, 10, Order.asc))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void getAddressesTotal_propagatesDatabaseError() {
        assertThatThrownBy(() -> reader.getAddressesTotal(STAKE_ADDRESS))
                .isInstanceOf(DataAccessException.class);
    }
}
