package com.bloxbean.cardano.yaci.store.script.helper;

import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.yaci.core.model.Datum;
import com.bloxbean.cardano.yaci.core.model.NativeScript;
import com.bloxbean.cardano.yaci.core.model.PlutusScript;
import com.bloxbean.cardano.yaci.core.model.PlutusScriptType;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScriptUtilTest {
    //Small stack so that the recursive CCL path overflows deterministically
    private static final long STACK_SIZE = 256 * 1024;
    private static final int DEEP_NESTING = 100_000;

    @Test
    void getDatumHash_whenDatumIsDeeplyNested_shouldHashItWithoutDecoding() throws Exception {
        String deepDatum = deeplyNestedListDatum(DEEP_NESTING);

        //Make sure the CCL path really overflows in this setup
        assertThatThrownBy(() -> runWithSmallStack(() -> PlutusData.deserialize(HexUtil.decodeHexString(deepDatum)).getDatumHash()))
                .isInstanceOf(StackOverflowError.class);

        String datumHash = runWithSmallStack(() -> ScriptUtil.getDatumHash(deepDatum));

        assertThat(datumHash).isEqualTo(Datum.cborToHash(HexUtil.decodeHexString(deepDatum)));
    }

    @Test
    void getDatumHash_whenDatumIsShallow_shouldReturnHash() throws Exception {
        String datum = deeplyNestedListDatum(2); // [[0]]

        String datumHash = runWithSmallStack(() -> ScriptUtil.getDatumHash(datum));

        assertThat(datumHash).isEqualTo("cbf52500a85f3acc9ae11269cee42ce30b00ebe686877bdf310b00010b56a55d");
    }

    /**
     * The hash is blake2b-256 of the bytes as on chain. Each of these is valid Plutus data that cardano-client-lib
     * would re-encode differently (sorted map keys, chunked big integer, compact or unreadable constructors), so
     * hashing its re-encoding gives another datum's hash or none.
     */
    @Test
    void getDatumHash_shouldHashTheBytesAsTheyAre() throws Exception {
        String[][] cases = {
                {"a201010000", "373b2b821fd81d14f92569c08df04cc23cc24c0e2f5c8a9874f07bb8bb6592c7"}, // {1: 1, 0: 0}
                {"c249010000000000000001", "50cdd52c02ddda3f6a5fe22d0ab7122d37200addfa5f209449e37d089b38164f"}, // 2^64+1
                {"d8669f0380ff", "14ecaafa91a1452fd9f5d79210fbc85acf8d724e3377925bf94781f00fc8d97f"}, // Constr 3 [], general form
                {"d866821bfffffffffffffffe80", "7c7ec3b66f4cb187eaf2a3d98a338c65ddfea6a08642b5a6804a23cc67baf47d"} // Constr 2^64-2 []
        };
        for (String[] c : cases) {
            assertThat(ScriptUtil.getDatumHash(c[0])).as(c[0]).isEqualTo(c[1]);
            assertThat(ScriptUtil.getDatumHash(new Datum(null, c[0], null))).as(c[0]).isEqualTo(c[1]);
        }
        assertThat(ScriptUtil.getDatumHash((String) null)).isNull();
        assertThat(ScriptUtil.getDatumHash("")).isNull();
    }

    @Test
    void getDatumHash_whenYaciDatumHasHash_shouldUseItWithoutDeserializing() throws Exception {
        String yaciHash = "923918e403bf43c34b4ef6b48eb2ee04babed17320d8d1b9ff9ad086e86f44ec";
        Datum datum = new Datum(yaciHash, deeplyNestedListDatum(DEEP_NESTING), null);

        String datumHash = runWithSmallStack(() -> ScriptUtil.getDatumHash(datum));

        assertThat(datumHash).isEqualTo(yaciHash);
    }

    @Test
    void getDatumHash_whenYaciDatumHasNoHash_shouldCalculateFromCbor() throws Exception {
        Datum datum = new Datum(null, deeplyNestedListDatum(2), null);

        String datumHash = runWithSmallStack(() -> ScriptUtil.getDatumHash(datum));

        assertThat(datumHash).isEqualTo("cbf52500a85f3acc9ae11269cee42ce30b00ebe686877bdf310b00010b56a55d");
    }

    @Test
    void getNativeScriptHash_whenScriptIsDeeplyNested_shouldThrowIllegalStateException() {
        NativeScript nativeScript = new NativeScript(1, deeplyNestedNativeScriptJson(DEEP_NESTING));

        assertThatThrownBy(() -> runWithSmallStack(() -> ScriptUtil.getNativeScriptHash(nativeScript)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void deserializeScriptRef_whenPlutusScriptRefIsValid_shouldReturnScript() throws Exception {
        // [2, h'480100002221200101'] (PlutusV2 always-succeeds, cardano-cli cborHex 49480100002221200101)
        String scriptRef = "820249480100002221200101";

        PlutusScript plutusScript = runWithSmallStack(() -> ScriptUtil.deserializeScriptRef(scriptRef));

        assertThat(plutusScript.getType()).isEqualTo(PlutusScriptType.PlutusScriptV2);
        assertThat(ScriptUtil.getPlutusScriptHash(plutusScript)).isEqualTo("3a888d65f16790950a72daee1f63aa05add6d268434107cfa5b67712");
    }

    @Test
    void deserializeScriptRef_whenScriptRefIsDeeplyNested_shouldThrowCborRuntimeException() {
        byte[] scriptRef = HexUtil.decodeHexString(deeplyNestedNativeScriptRef(DEEP_NESTING));

        assertThatThrownBy(() -> runWithSmallStack(() -> ScriptUtil.deserializeScriptRef(scriptRef)))
                .isInstanceOf(CborRuntimeException.class);
    }

    @Test
    void deserializeScriptRef_whenHexScriptRefIsDeeplyNested_shouldReturnNull() throws Exception {
        String scriptRef = deeplyNestedNativeScriptRef(DEEP_NESTING);

        PlutusScript plutusScript = runWithSmallStack(() -> ScriptUtil.deserializeScriptRef(scriptRef));

        assertThat(plutusScript).isNull();
    }

    /**
     * [0, ScriptAll[ScriptAll[ ... [ScriptPubkey] ... ]]], ScriptAll = [1, [scripts]]
     */
    private static String deeplyNestedNativeScriptRef(int depth) {
        return "8200" + "820181".repeat(depth) + "8200581cad7a7b87959173fc9eac9a85891cc93892f800dd45c0544128228884";
    }

    /**
     * List of list of ... of integer 0, encoded as definite length CBOR arrays (0x81 ... 0x81 0x00)
     */
    private static String deeplyNestedListDatum(int depth) {
        return "81".repeat(depth) + "00";
    }

    private static String deeplyNestedNativeScriptJson(int depth) {
        String sig = "{\"type\":\"sig\",\"keyHash\":\"ad7a7b87959173fc9eac9a85891cc93892f800dd45c0544128228884\"}";
        return "{\"type\":\"all\",\"scripts\":[".repeat(depth) + sig + "]}".repeat(depth);
    }

    private static <T> T runWithSmallStack(Callable<T> callable) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                result.set(callable.call());
            } catch (Throwable t) {
                error.set(t);
            }
        }, "small-stack", STACK_SIZE);
        thread.start();
        thread.join();

        Throwable t = error.get();
        if (t instanceof Exception e)
            throw e;
        if (t instanceof Error e)
            throw e;

        return result.get();
    }
}
