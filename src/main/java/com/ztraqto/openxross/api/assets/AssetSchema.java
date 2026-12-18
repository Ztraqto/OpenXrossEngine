package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ztraqto.openxross.core.security.SecureJson;
import java.util.*;

/** Portable, bounded schema subset used by both Common Assets implementations. */
public final class AssetSchema {
    private static final Set<String> KEYS = Set.of("type", "properties", "required", "additionalProperties", "items", "maxItems", "maxLength", "minimum", "maximum", "enum", "assetType");
    private static final Set<String> TYPES = Set.of("object", "array", "string", "integer", "number", "boolean", "null");
    private final JsonNode schema;
    public AssetSchema(JsonNode schema) {
        Objects.requireNonNull(schema);
        CommonAssets.portable(schema,65536);
        check(schema, 0);
        this.schema = schema.deepCopy();
    }
    public JsonNode json() { return schema.deepCopy(); }
    private static void check(JsonNode s, int depth) {
        if (depth > 32 || !s.isObject() || !s.path("type").isTextual() || !TYPES.contains(s.path("type").asText())) throw new IllegalArgumentException("Invalid schema type/depth");
        s.fieldNames().forEachRemaining(k -> { if (!KEYS.contains(k)) throw new IllegalArgumentException("Unknown schema keyword: " + k); });
        if (s.has("assetType")) {
            if (!s.path("type").asText().equals("string") || !s.get("assetType").isTextual()) throw new IllegalArgumentException("Invalid assetType");
            CommonAssets.id(s.get("assetType").asText());
        }
        if (s.has("properties")) {
            if (!s.get("properties").isObject() || !s.path("type").asText().equals("object")) throw new IllegalArgumentException("Invalid properties");
            s.get("properties").elements().forEachRemaining(child -> check(child, depth + 1));
        }
        if (s.has("required")) {
            if (!s.get("required").isArray() || !s.path("type").asText().equals("object")) throw new IllegalArgumentException("Invalid required");
            Set<String> seen = new HashSet<>();
            for (JsonNode r : s.get("required")) if (!r.isTextual() || !s.path("properties").has(r.asText()) || !seen.add(r.asText())) throw new IllegalArgumentException("Invalid required property");
        }
        if (s.has("additionalProperties") && (!s.get("additionalProperties").isBoolean() || !s.path("type").asText().equals("object"))) throw new IllegalArgumentException("Invalid additionalProperties");
        if (s.has("items")) { if (!s.path("type").asText().equals("array")) throw new IllegalArgumentException("Invalid items"); check(s.get("items"), depth + 1); }
        for (String key : List.of("maxItems", "maxLength")) if (s.has(key) && (!s.get(key).isIntegralNumber() || !s.get(key).canConvertToInt() || s.get(key).asInt() < 0 || !s.path("type").asText().equals(key.equals("maxItems") ? "array" : "string"))) throw new IllegalArgumentException("Invalid " + key);
        for (String key : List.of("minimum", "maximum")) if (s.has(key) && (!s.get(key).isNumber() || !Double.isFinite(s.get(key).asDouble()) || !Set.of("integer", "number").contains(s.path("type").asText()))) throw new IllegalArgumentException("Invalid numeric bound");
        if (s.has("minimum") && s.has("maximum") && s.get("minimum").doubleValue() > s.get("maximum").doubleValue()) throw new IllegalArgumentException("Reversed numeric bounds");
        if (s.has("enum") && (!s.get("enum").isArray() || s.get("enum").isEmpty())) throw new IllegalArgumentException("Invalid enum");
        if (s.toString().length() > 65536) throw new IllegalArgumentException("Schema too large");
    }
    // Common numeric semantics are IEEE-754 binary64, including nested enum values.
    private static boolean equivalent(JsonNode a,JsonNode b){
        if(a.isNumber()&&b.isNumber())return a.doubleValue()==b.doubleValue();
        if(a.isArray()&&b.isArray()){if(a.size()!=b.size())return false;for(int i=0;i<a.size();i++)if(!equivalent(a.get(i),b.get(i)))return false;return true;}
        if(a.isObject()&&b.isObject()){if(a.size()!=b.size())return false;var keys=a.fieldNames();while(keys.hasNext()){String k=keys.next();if(!b.has(k)||!equivalent(a.get(k),b.get(k)))return false;}return true;}
        return a.equals(b);
    }
    public List<String> validate(JsonNode data) { List<String> errors = new ArrayList<>(); visit(schema, data, "$", errors, 0); return List.copyOf(errors); }
    private static void error(List<String> errors, String path, String reason) { if (errors.size() < 128) errors.add(path + ": " + reason); }
    private static void visit(JsonNode s, JsonNode v, String path, List<String> errors, int depth) {
        if (depth > 64) { error(errors, path, "depth"); return; }
        boolean type = switch (s.path("type").asText()) {
            case "object" -> v.isObject(); case "array" -> v.isArray(); case "string" -> v.isTextual();
            case "integer" -> v.isIntegralNumber() && v.canConvertToLong() && Math.abs(v.doubleValue()) <= 9007199254740991d;
            case "number" -> v.isNumber() && Double.isFinite(v.doubleValue()); case "boolean" -> v.isBoolean(); case "null" -> v.isNull(); default -> false;
        };
        if (!type) { error(errors, path, "type"); return; }
        if (s.has("enum")) { boolean found = false; for (JsonNode item : s.get("enum")) if (equivalent(item,v)) found = true; if (!found) error(errors, path, "enum"); }
        if (v.isObject()) {
            for (JsonNode r : s.path("required")) if (!v.has(r.asText())) error(errors, path + "/" + r.asText(), "required");
            v.fields().forEachRemaining(e -> { JsonNode child = s.path("properties").get(e.getKey()); if (child != null) visit(child,e.getValue(),path + "/" + e.getKey().replace("~","~0").replace("/","~1"),errors,depth+1); else if (!s.path("additionalProperties").asBoolean(true)) error(errors,path,"additionalProperties"); });
        }
        if (v.isArray()) {
            if (s.has("maxItems") && v.size() > s.get("maxItems").asInt()) error(errors,path,"maxItems");
            if (s.has("items")) for (int i=0;i<v.size();i++) visit(s.get("items"),v.get(i),path + "/" + i,errors,depth+1);
        }
        if (v.isTextual() && s.has("maxLength") && v.textValue().codePointCount(0,v.textValue().length()) > s.get("maxLength").asInt()) error(errors,path,"maxLength");
        if (v.isNumber()) {
            if (s.has("minimum") && v.doubleValue() < s.get("minimum").doubleValue()) error(errors,path,"minimum");
            if (s.has("maximum") && v.doubleValue() > s.get("maximum").doubleValue()) error(errors,path,"maximum");
        }
    }
}
