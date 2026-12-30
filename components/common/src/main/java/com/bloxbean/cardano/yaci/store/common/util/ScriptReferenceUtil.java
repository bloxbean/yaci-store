package com.bloxbean.cardano.yaci.store.common.util;

import co.nstant.in.cbor.CborException;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.plutus.spec.PlutusV1Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV2Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.spec.Script;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScript;
import com.bloxbean.cardano.yaci.core.model.serializers.util.CborSlice;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

@Slf4j
public class ScriptReferenceUtil {

    //TODO -- Move this to cardano-client-lib
    /**
     * Deserialize to {@link Script} based on the type in serialized bytes.
     * Serialized bytes is a Cbor Array follows cardano-cli format. This is a fallback method if the standard deserialization is
     * not successful.
     * The serializedPlutusScript parameter contains both type and script body.
     * @param serializedScriptRef
     * @return NativeScript, PlutusV1Script, PlutusV2Script, PlutusV3Script or PlutusV4Script
     */
    public static Script deserializeScriptRef(byte[] serializedScriptRef) {
        Array scriptArray = (Array) com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.deserialize(serializedScriptRef);
        List<DataItem> dataItemList = scriptArray.getDataItems();
        if (dataItemList == null || dataItemList.size() == 0) {
            throw new CborRuntimeException("Script deserialization failed. Invalid no of DataItem");
        }

        int type = ((UnsignedInteger) dataItemList.get(0)).getValue().intValue();
        try {
            if (type == 0) { //Native script
                Array scriptBytes = ((Array) dataItemList.get(1));
                return NativeScript.deserialize(scriptBytes);
            } else if (type == 1) {
                ByteString scriptBytes = ((ByteString) dataItemList.get(1));
                return PlutusV1Script.deserialize(scriptBytes);
            } else if (type == 2) {
                ByteString scriptBytes = ((ByteString) dataItemList.get(1));
                return PlutusV2Script.deserialize(scriptBytes);
            } else if (type == 3) {
                ByteString scriptBytes = ((ByteString) dataItemList.get(1));
                return PlutusV3Script.deserialize(scriptBytes);
            } else if (type == PlutusV4Script.TYPE) { //Dijkstra era
                ByteString scriptBytes = ((ByteString) dataItemList.get(1));
                return PlutusV4Script.deserialize(scriptBytes);
            } else {
                throw new CborRuntimeException("Invalid type : " + type);
            }
        } catch (Exception e) {
            throw new CborRuntimeException("Script deserialization failed.", e);
        }
    }

    /**
     * Get the script hash from the script reference bytes
     * @param scriptRefBytes
     * @return script hash
     */
    public static String getReferenceScriptHash(byte[] scriptRefBytes) throws CborSerializationException {
        Script script = deserializeScriptRef(scriptRefBytes);
        if (script.getScriptType() == 0) {
            // Native script hash = blake2b-224(0x00 || original script bytes)
            try {
                byte[] nativeScriptBytes = CborSlice.arrayItem(scriptRefBytes, 1).bytes();
                byte[] hashInput = new byte[nativeScriptBytes.length + 1];
                System.arraycopy(nativeScriptBytes, 0, hashInput, 1, nativeScriptBytes.length);
                return HexUtil.encodeHexString(Blake2bUtil.blake2bHash224(hashInput));
            } catch (CborException e) {
                throw new CborRuntimeException("Native script slicing failed.", e);
            }
        }
        return HexUtil.encodeHexString(script.getScriptHash());
    }
}
