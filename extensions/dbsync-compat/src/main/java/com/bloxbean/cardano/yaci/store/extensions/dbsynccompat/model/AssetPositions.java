package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** Maps each non-lovelace unit of an output to its 1-based position among the non-lovelace entries, in array order. */
public final class AssetPositions {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AssetPositions() {
    }

    /**
     * Reads the units of an output's amounts array and numbers the non-lovelace ones, skipping lovelace.
     *
     * @param amountsJson yaci's {@code address_utxo.amounts}: a JSON array of objects with a {@code unit} field
     * @return unit to position. A unit repeated within one output should not occur; the first position is kept.
     */
    public static Map<String, Integer> of(String amountsJson) {
        Map<String, Integer> positions = new LinkedHashMap<>();
        if (amountsJson == null || amountsJson.isBlank()) {
            return positions;
        }
        JsonNode amounts;
        try {
            amounts = MAPPER.readTree(amountsJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("amounts is not valid JSON", e);
        }
        int position = 0;
        for (JsonNode amount : amounts) {
            String unit = amount.path("unit").asText();
            if ("lovelace".equals(unit)) {
                continue;
            }
            position++;
            positions.putIfAbsent(unit, position);
        }
        return positions;
    }
}
