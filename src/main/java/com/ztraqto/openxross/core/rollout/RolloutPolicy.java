package com.ztraqto.openxross.core.rollout;

import com.fasterxml.jackson.databind.JsonNode;
import com.ztraqto.openxross.api.rollout.RingRolloutDefinition;
import com.ztraqto.openxross.api.rollout.RolloutFeature;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Parsed, validated {@code oxe.ring-rollout/1} document. Validation is strict and mirrors the
 * TypeScript validator of the operator side (shared vectors: {@code ringrollout/vectors.json}).
 */
public record RolloutPolicy(
        long revision,
        String defaultRing,
        int totalShards,
        Map<Integer, String> shardRings,
        Map<String, String> guildRings,
        Map<String, Entry> features,
        JsonNode document) {

    public static final String SCHEMA = "oxe.ring-rollout/1";
    public static final int MAX_BYTES = 262_144;
    static final int MAX_FEATURES = 256;
    static final int MAX_OVERRIDES = 5_000;
    static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Set<String> TOP_LEVEL = Set.of(
            "schema", "service", "revision", "rings", "defaultRing", "totalShards", "shardRings", "guildRings", "features");
    private static final Set<String> ENTRY_KEYS = Set.of("default", "rollout", "rings", "shards", "guilds");
    static final Pattern GUILD = Pattern.compile("[0-9]{17,20}");
    private static final Pattern SHARD_KEY = Pattern.compile("0|[1-9][0-9]{0,4}");
    static final Pattern VALUE = Pattern.compile("[A-Za-z0-9:._-]{1,40}");

    /** One feature entry. Override maps are immutable. */
    public record Entry(String defaultValue, String rollout, Map<String, String> rings,
                        Map<Integer, String> shards, Map<String, String> guilds) {
    }

    /** Thrown for any document that must be rejected as a whole. */
    public static final class InvalidPolicyException extends IllegalArgumentException {
        public InvalidPolicyException(String message) {
            super(message);
        }
    }

    /**
     * @param registered values of these features must be {@code on}/{@code off}
     */
    public static RolloutPolicy parse(JsonNode document, RingRolloutDefinition definition, Set<String> registered) {
        if (document == null || !document.isObject()) throw invalid("Policy must be a JSON object.");
        for (Iterator<String> names = document.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!TOP_LEVEL.contains(name)) throw invalid("Unknown policy key: " + name);
        }
        if (!SCHEMA.equals(text(document, "schema"))) throw invalid("Unsupported policy schema.");
        if (!definition.service().equals(text(document, "service"))) throw invalid("Policy service does not match.");
        JsonNode revisionNode = document.get("revision");
        if (revisionNode == null || !revisionNode.isIntegralNumber() || !revisionNode.canConvertToLong()
                || revisionNode.longValue() < 0L || revisionNode.longValue() > MAX_SAFE_INTEGER) {
            throw invalid("revision must be a non-negative safe integer.");
        }
        JsonNode ringsNode = document.get("rings");
        if (ringsNode == null || !ringsNode.isArray()) throw invalid("rings must be an array.");
        List<String> rings = new ArrayList<>();
        for (JsonNode ring : ringsNode) {
            if (!ring.isTextual()) throw invalid("rings must contain names.");
            rings.add(ring.textValue());
        }
        if (!RingRolloutDefinition.validRings(rings)) throw invalid("rings are invalid.");
        if (!rings.equals(definition.rings())) throw invalid("Policy rings differ from the registered ring order.");
        String defaultRing = text(document, "defaultRing");
        if (!rings.contains(defaultRing)) throw invalid("defaultRing must be one of the rings.");
        JsonNode totalNode = document.get("totalShards");
        if (totalNode == null || !totalNode.isIntegralNumber() || !totalNode.canConvertToInt()
                || totalNode.intValue() < 1 || totalNode.intValue() > 65_536) {
            throw invalid("totalShards must be between 1 and 65536.");
        }
        int totalShards = totalNode.intValue();
        Function<String, String> ringValue = value -> {
            if (!rings.contains(value)) throw invalid("Unknown ring: " + value);
            return value;
        };
        Map<Integer, String> shardRings = shardMap(document.get("shardRings"), "shardRings", totalShards, ringValue);
        Map<String, String> guildRings = guildMap(document.get("guildRings"), "guildRings", ringValue);

        Map<String, Entry> features = new HashMap<>();
        JsonNode featuresNode = document.get("features");
        if (featuresNode != null) {
            if (!featuresNode.isObject()) throw invalid("features must be an object.");
            if (featuresNode.size() > MAX_FEATURES) throw invalid("Too many features.");
            for (Map.Entry<String, JsonNode> field : featuresNode.properties()) {
                String id = field.getKey();
                if (!RolloutFeature.ID.matcher(id).matches()) throw invalid("Invalid feature id: " + id);
                boolean strict = registered.contains(id);
                Function<String, String> value = candidate -> {
                    if (!VALUE.matcher(candidate).matches()) throw invalid("Invalid value for " + id + ".");
                    if (strict && !RolloutFeature.ON.equals(candidate) && !RolloutFeature.OFF.equals(candidate)) {
                        throw invalid("Feature " + id + " accepts only on/off.");
                    }
                    return candidate;
                };
                features.put(id, entry(id, field.getValue(), rings, totalShards, value, ringValue));
            }
        }
        return new RolloutPolicy(revisionNode.longValue(), defaultRing, totalShards, Map.copyOf(shardRings),
                Map.copyOf(guildRings), Map.copyOf(features), document.deepCopy());
    }

    private static Entry entry(String id, JsonNode node, List<String> rings, int totalShards,
                               Function<String, String> value, Function<String, String> ringValue) {
        if (node == null || !node.isObject()) throw invalid("Feature " + id + " must be an object.");
        for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!ENTRY_KEYS.contains(name)) throw invalid("Unknown key " + name + " in feature " + id + ".");
        }
        String defaultValue = null;
        if (node.has("default")) defaultValue = value.apply(requireText(node.get("default"), id + ".default"));
        String rollout = null;
        if (node.has("rollout")) rollout = ringValue.apply(requireText(node.get("rollout"), id + ".rollout"));
        Map<String, String> ringValues = new HashMap<>();
        JsonNode ringsNode = node.get("rings");
        if (ringsNode != null) {
            if (!ringsNode.isObject() || ringsNode.size() > rings.size()) throw invalid(id + ".rings must be an object of rings.");
            for (Map.Entry<String, JsonNode> field : ringsNode.properties()) {
                ringValue.apply(field.getKey());
                ringValues.put(field.getKey(), value.apply(requireText(field.getValue(), id + ".rings")));
            }
        }
        Map<Integer, String> shards = shardMap(node.get("shards"), id + ".shards", totalShards, value);
        Map<String, String> guilds = guildMap(node.get("guilds"), id + ".guilds", value);
        return new Entry(defaultValue, rollout, Map.copyOf(ringValues), Map.copyOf(shards), Map.copyOf(guilds));
    }

    private static Map<Integer, String> shardMap(JsonNode node, String label, int totalShards, Function<String, String> value) {
        Map<Integer, String> result = new HashMap<>();
        if (node == null) return result;
        if (!node.isObject() || node.size() > MAX_OVERRIDES) throw invalid(label + " must be an object.");
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!SHARD_KEY.matcher(field.getKey()).matches()) throw invalid(label + " has an invalid shard key.");
            int shard = Integer.parseInt(field.getKey());
            if (shard >= totalShards) throw invalid(label + " shard is outside totalShards.");
            result.put(shard, value.apply(requireText(field.getValue(), label)));
        }
        return result;
    }

    private static Map<String, String> guildMap(JsonNode node, String label, Function<String, String> value) {
        Map<String, String> result = new HashMap<>();
        if (node == null) return result;
        if (!node.isObject() || node.size() > MAX_OVERRIDES) throw invalid(label + " must be an object.");
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!GUILD.matcher(field.getKey()).matches()) throw invalid(label + " has an invalid Guild id.");
            result.put(field.getKey(), value.apply(requireText(field.getValue(), label)));
        }
        return result;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static String requireText(JsonNode node, String label) {
        if (node == null || !node.isTextual()) throw invalid(label + " must be a string.");
        return node.textValue();
    }

    private static InvalidPolicyException invalid(String message) {
        return new InvalidPolicyException(message);
    }
}
