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
        // a CBOR map of key 2 to 1, then key 1 to 2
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

    @Test
    void tagsOnTheWrongTypeAreRejected() {
        // 102 must be [uint, array]
        assertThatThrownBy(() -> convert("d86680")).isInstanceOf(IllegalArgumentException.class);       // []
        assertThatThrownBy(() -> convert("d8668101")).isInstanceOf(IllegalArgumentException.class);     // [1]
        assertThatThrownBy(() -> convert("d8668301808" + "0")).isInstanceOf(IllegalArgumentException.class); // 3 elements
        assertThatThrownBy(() -> convert("d8668241aa80")).isInstanceOf(IllegalArgumentException.class); // [bytes, []]
        assertThatThrownBy(() -> convert("d866820101")).isInstanceOf(IllegalArgumentException.class);   // [1, 1]
        assertThatThrownBy(() -> convert("d866822080")).isInstanceOf(IllegalArgumentException.class);   // [-1, []]
        // 2 and 3 must wrap bytes
        assertThatThrownBy(() -> convert("c201")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> convert("c380")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> convert("c3a0")).isInstanceOf(IllegalArgumentException.class);
        for (String hex : new String[]{"d87941aa", "d87901", "d9050001", "d87fa0", "d9050041aa"}) {
            assertThatThrownBy(() -> convert(hex)).as(hex).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void nestedTagsOnTheWrongTypeAreRejected() {
        assertThatThrownBy(() -> convert("d8799fd87901ff")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> convert("81c201")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void trailingOrMultipleTopLevelItemsAreRejected() {
        assertThatThrownBy(() -> convert("d87980f5")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> convert("d87980d87980")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> convert("0101")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> convert("")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deepNestingIsRejectedNotAStackOverflow() {
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < 500_000; i++) {
            hex.append("81");
        }
        hex.append("01");
        assertThatThrownBy(() -> convert(hex.toString())).isInstanceOf(IllegalArgumentException.class);
    }
}
