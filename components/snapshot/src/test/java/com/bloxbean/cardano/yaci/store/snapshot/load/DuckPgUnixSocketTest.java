package com.bloxbean.cardano.yaci.store.snapshot.load;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DuckPgUnixSocketTest {
    private static final String FACTORY = "socketFactory=org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg";
    private static final String SOCKET = FACTORY + "&socketFactoryArg=";

    private String connection(String query) {
        String url = "jdbc:postgresql://localhost:5432/bench?" + query;
        var options = new ImportOptions(Path.of("manifest"), Path.of("."), Path.of("."), url,
                "fixture", "", "public", "preprod", 1, 1, 10, 1, "512MB", 0,
                true, false, List.of(), false, false);
        return DuckPgSession.pgConnectionString(options);
    }

    @Test
    void usesTheSocketFileEvenWhenTheJdbcPortIsDifferent() {
        assertThat(connection(SOCKET + "%2Frun%2Fpg%20fixture%2F.s.PGSQL.5544&sslmode=disable"))
                .contains("host='/run/pg fixture'", "port='5544'", "dbname='bench'", "sslmode='disable'")
                .doesNotContain("localhost", "socketFactory");
        assertThat(connection(SOCKET + "%2F.s.PGSQL.5432")).contains("host='/'", "port='5432'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "relative/.s.PGSQL.5432", "/tmp/custom", "/tmp/.s.PGSQL.65536",
            "/tmp/.s.PGSQL.0", "/tmp/.s.PGSQL.05432", "/one,two/.s.PGSQL.5432"})
    void requiresAStandardSocketThatLibpqCanAddress(String filename) {
        assertThatIllegalArgumentException().isThrownBy(() -> connection(SOCKET + filename));
    }

    @Test
    void rejectsUnpairedOrUnknownFactoriesAndRequiredTls() {
        assertThatIllegalArgumentException().isThrownBy(() -> connection(FACTORY));
        assertThatIllegalArgumentException().isThrownBy(() -> connection("socketFactoryArg=/tmp/.s.PGSQL.5432"));
        assertThatIllegalArgumentException().isThrownBy(() -> connection("socketFactory=other.Factory&socketFactoryArg=/tmp/.s.PGSQL.5432"));
        assertThatIllegalArgumentException().isThrownBy(() -> connection(SOCKET + "/tmp/.s.PGSQL.5432&sslmode=require"));
        assertThatIllegalArgumentException().isThrownBy(() -> connection(SOCKET + "/tmp/.s.PGSQL.5432&ssl=true"));
    }
}
