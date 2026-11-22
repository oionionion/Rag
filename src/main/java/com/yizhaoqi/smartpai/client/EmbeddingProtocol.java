package com.yizhaoqi.smartpai.client;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Shared by batch/query embedding and the admin connectivity probe. */
public final class EmbeddingProtocol {
    private EmbeddingProtocol() {}

    public static Map<String, Object> request(String model, List<String> input, Integer dimension, Boolean sendDimensions) {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", model);
        body.put("input", input);
        body.put("encoding_format", "float");
        boolean resizable = sendDimensions != null ? sendDimensions : !model.toLowerCase(Locale.ROOT).contains("bge-m3");
        if (dimension != null && resizable) body.put("dimensions", dimension);
        return body;
    }

    public static List<float[]> vectors(JsonNode root, int count, Integer dimension) {
        JsonNode data = root == null ? null : root.get("data");
        if (data == null || !data.isArray() || data.size() != count) {
            throw new IllegalArgumentException("Embedding count mismatch");
        }
        float[][] ordered = new float[count][];
        Integer expected = dimension;
        boolean indexed = count > 0 && data.get(0).has("index");
        for (int position = 0; position < count; position++) {
            JsonNode item = data.get(position), index = item.get("index"), vector = item.path("embedding");
            if (indexed != (index != null) || (indexed && (!index.isIntegralNumber() || !index.canConvertToInt()))) {
                throw new IllegalArgumentException("Invalid embedding index");
            }
            int i = indexed ? index.intValue() : position;
            if (i < 0 || i >= count || ordered[i] != null) throw new IllegalArgumentException("Invalid embedding index");
            if (expected == null) expected = vector.size();
            if (!vector.isArray() || vector.isEmpty() || vector.size() != expected) {
                throw new IllegalArgumentException("Embedding dimension mismatch; check the active model and index");
            }
            ordered[i] = new float[expected];
            for (int k = 0; k < expected; k++) {
                JsonNode value = vector.get(k);
                if (!value.isNumber() || !Float.isFinite(value.floatValue())) throw new IllegalArgumentException("Invalid embedding value");
                ordered[i][k] = value.floatValue();
            }
        }
        return Arrays.asList(ordered);
    }
}
