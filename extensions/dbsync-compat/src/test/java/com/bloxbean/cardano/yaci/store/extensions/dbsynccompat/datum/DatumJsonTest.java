package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.datum;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatumJsonTest {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private static JsonNode convert(String hex) throws Exception {
        return MAPPER.readTree(DatumJson.toDbSyncJson(HexFormat.of().parseHex(hex)));
    }

    @Test
    void goldenDatumsMatchDbSync() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/datum-golden.json")) {
            JsonNode golden = MAPPER.readTree(in);
            assertThat(golden.size()).isGreaterThanOrEqualTo(8);
            for (JsonNode g : golden) {
                assertThat(convert(g.get("cbor").asText())).as(g.get("cbor").asText()).isEqualTo(g.get("value"));
            }
        }
    }

    @Test
    void emptyConstructor() throws Exception {
        assertThat(convert("d87980")).isEqualTo(MAPPER.readTree("{\"fields\": [], \"constructor\": 0}"));
    }

    @Test
    void alternativeConstructorTags() throws Exception {
        // tag 1280 -> constructor 7, tag 102 -> [constructor, fields]
        assertThat(convert("d9050080")).isEqualTo(MAPPER.readTree("{\"fields\": [], \"constructor\": 7}"));
        assertThat(convert("d8668218c880")).isEqualTo(MAPPER.readTree("{\"fields\": [], \"constructor\": 200}"));
    }

    @Test
    void bignumBecomesJsonNumber() throws Exception {
        JsonNode n = convert("c249010000000000000000");
        assertThat(n.get("int").isNumber()).isTrue();
        assertThat(n.get("int").bigIntegerValue()).isEqualTo(new java.math.BigInteger("18446744073709551616"));
        assertThat(DatumJson.toDbSyncJson(HexFormat.of().parseHex("c249010000000000000000")))
                .contains("18446744073709551616").doesNotContain("\"18446744073709551616\"");
    }

    @Test
    void negativeBignumBecomesJsonNumber() throws Exception {
        // tag 3 of 2^64 encodes -1 - 2^64 = -18446744073709551617
        JsonNode n = convert("c349010000000000000000");
        assertThat(n.get("int").isNumber()).isTrue();
        assertThat(n.get("int").bigIntegerValue()).isEqualTo(new java.math.BigInteger("-18446744073709551617"));
    }

    @Test
    void longChunkedBytesAreConcatenated() throws Exception {
        String c1 = "ab".repeat(64), c2 = "cd".repeat(36);
        JsonNode n = convert("5f5840" + c1 + "5824" + c2 + "ff");
        assertThat(n.get("bytes").asText()).isEqualTo(c1 + c2).hasSize(200);
    }

    @Test
    void mapPreservesCborOrder() throws Exception {
        // {2: 1, 1: 2}
        JsonNode n = convert("a202010102");
        assertThat(n.get("map").get(0).get("k").get("int").asInt()).isEqualTo(2);
        assertThat(n.get("map").get(1).get("k").get("int").asInt()).isEqualTo(1);
    }

    @Test
    void nonPlutusValuesAreRejected() {
        assertThatThrownBy(() -> convert("f5")).isInstanceOf(IllegalArgumentException.class);   // true
        assertThatThrownBy(() -> convert("f6")).isInstanceOf(IllegalArgumentException.class);   // null
        assertThatThrownBy(() -> convert("f93c00")).isInstanceOf(IllegalArgumentException.class); // 1.0
        assertThatThrownBy(() -> convert("c101")).isInstanceOf(IllegalArgumentException.class); // tag 1
        assertThatThrownBy(() -> convert("6161")).isInstanceOf(IllegalArgumentException.class); // text
    }
}
