package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.datum;

import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.plutus.spec.MapPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.MajorType;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.Tag;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Converts a datum's CBOR to db-sync's "detailed schema" JSON ({@code datum.value}). */
public final class DatumJson {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private DatumJson() {
    }

    /**
     * Converts a datum's CBOR to the JSON text db-sync stores in {@code datum.value}: constructors as
     * {@code {"constructor", "fields"}}, integers as {@code {"int"}}, byte strings as lower-case hex {@code {"bytes"}},
     * lists as {@code {"list"}} and maps as {@code {"map"}} of {@code {"k", "v"}} entries.
     *
     * @param cbor the datum's CBOR bytes; must hold exactly one Plutus data item
     * @return the JSON text
     * @throws IllegalArgumentException if the CBOR is not Plutus data (bool, text, float, null, unknown tag)
     */
    public static String toDbSyncJson(byte[] cbor) {
        PlutusData data;
        try {
            // PlutusData.deserialize silently ignores tags it does not know (a tagged int comes back as a plain int),
            // so check the raw CBOR first.
            List<DataItem> items = CborDecoder.decode(cbor);
            if (items.size() != 1) {
                throw new IllegalArgumentException("expected exactly one CBOR item, found " + items.size());
            }
            checkTags(items.get(0));
            data = PlutusData.deserialize(cbor);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (StackOverflowError e) {
            throw new IllegalArgumentException("datum nesting too deep", e);
        } catch (Exception e) {
            throw new IllegalArgumentException("not Plutus data: " + e.getMessage(), e);
        }
        try {
            return MAPPER.writeValueAsString(convert(data));
        } catch (StackOverflowError e) {
            throw new IllegalArgumentException("datum nesting too deep", e);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Only the tags Plutus data uses (2/3 bignums, 102, 121..127, 1280..1400 constructors), each on the right type. */
    private static void checkTags(DataItem item) {
        Tag tag = item.getTag();
        if (tag != null) {
            if (tag.getTag() != null) {
                throw new IllegalArgumentException("nested CBOR tags are not Plutus data");
            }
            checkTagWrapsRightType(tag.getValue(), item);
        }
        if (item == Special.BREAK) {
            return; // terminator of an indefinite-length array, map or string
        }
        MajorType type = item.getMajorType();
        if (type == MajorType.SPECIAL || type == MajorType.UNICODE_STRING) {
            throw new IllegalArgumentException("not Plutus data: CBOR " + type);
        }
        if (item instanceof Array a) {
            for (DataItem i : a.getDataItems()) {
                checkTags(i);
            }
        } else if (item instanceof co.nstant.in.cbor.model.Map m) {
            for (DataItem k : m.getKeys()) {
                checkTags(k);
                checkTags(m.get(k));
            }
        }
    }

    private static void checkTagWrapsRightType(long tag, DataItem item) {
        if (tag == 2 || tag == 3) {
            if (item.getMajorType() != MajorType.BYTE_STRING) {
                throw new IllegalArgumentException("CBOR tag " + tag + " must wrap a byte string");
            }
        } else if ((tag >= 121 && tag <= 127) || (tag >= 1280 && tag <= 1400)) {
            if (item.getMajorType() != MajorType.ARRAY) {
                throw new IllegalArgumentException("CBOR tag " + tag + " must wrap an array");
            }
        } else if (tag == 102) {
            List<DataItem> parts = item instanceof Array a ? elements(a) : null;
            if (parts == null || parts.size() != 2
                    || parts.get(0).getMajorType() != MajorType.UNSIGNED_INTEGER
                    || parts.get(0).getTag() != null
                    || parts.get(1).getMajorType() != MajorType.ARRAY) {
                throw new IllegalArgumentException("CBOR tag 102 must wrap [unsigned int, array]");
            }
        } else {
            throw new IllegalArgumentException("unexpected CBOR tag " + tag);
        }
    }

    /** Array elements without the BREAK terminator of an indefinite-length array. */
    private static List<DataItem> elements(Array a) {
        return a.getDataItems().stream().filter(i -> i != Special.BREAK).toList();
    }

    private static com.fasterxml.jackson.databind.JsonNode convert(PlutusData d) {
        if (d instanceof ConstrPlutusData c) {
            ObjectNode o = F.objectNode();
            o.put("constructor", c.getAlternative());
            ArrayNode fields = o.putArray("fields");
            if (c.getData() != null) {
                for (PlutusData f : c.getData().getPlutusDataList()) {
                    fields.add(convert(f));
                }
            }
            return o;
        }
        if (d instanceof BigIntPlutusData i) {
            return F.objectNode().put("int", i.getValue());
        }
        if (d instanceof BytesPlutusData b) {
            return F.objectNode().put("bytes", HexFormat.of().formatHex(b.getValue()));
        }
        if (d instanceof ListPlutusData l) {
            ArrayNode list = F.arrayNode();
            for (PlutusData e : l.getPlutusDataList()) {
                list.add(convert(e));
            }
            return F.objectNode().set("list", list);
        }
        if (d instanceof MapPlutusData m) {
            ArrayNode map = F.arrayNode();
            for (Map.Entry<PlutusData, PlutusData> e : m.getMap().entrySet()) {
                ObjectNode kv = F.objectNode();
                kv.set("k", convert(e.getKey()));
                kv.set("v", convert(e.getValue()));
                map.add(kv);
            }
            return F.objectNode().set("map", map);
        }
        throw new IllegalArgumentException("unexpected Plutus data " + d.getClass().getSimpleName());
    }
}
