package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ztraqto.openxross.core.security.SecureJson;
import java.util.*;

/** Transport-neutral operation dispatcher. A transport must supply its own authentication. */
public final class CommonAssetOperations {
    private final CommonAssets assets;
    public CommonAssetOperations(CommonAssets assets) { this.assets=Objects.requireNonNull(assets); }
    public JsonNode invoke(String operation, JsonNode args) {
        if (operation == null || args == null || !args.isObject()) throw new IllegalArgumentException("Invalid operation arguments");
        return switch(operation) {
            case "operations.describe" -> {
                fields(args);
                try(var in=CommonAssetOperations.class.getResourceAsStream("/common-assets/editor-operations.json")) {yield SecureJson.newMapper().readTree(Objects.requireNonNull(in));}
                catch(java.io.IOException e){throw new IllegalStateException("Operation contract unavailable",e);}
            }
            case "capabilities" -> { fields(args); yield SecureJson.newMapper().createObjectNode().put("protocol",1).put("maxProjectBytes",CommonAssets.MAX_BYTES).put("optimisticRevision",true).put("executionRequiresValidation",true).set("operations",SecureJson.newMapper().valueToTree(List.of("capabilities","operations.describe","types.list","types.index","types.get","project.get","project.validate","project.replace","asset.get","asset.resolve","project.history","project.undo","project.redo"))); }
            case "types.list" -> {fields(args);yield assets.catalog();}
            case "types.index" -> {fields(args);yield assets.typeIndex();}
            case "types.get" -> {fields(args,"type","typeVersion");JsonNode v=args.get("typeVersion");if(!args.get("type").isTextual()||!v.isIntegralNumber()||!v.canConvertToInt()||v.intValue()<1)throw new IllegalArgumentException("Invalid type descriptor request");yield assets.type(args.get("type").asText(),v.intValue());}
            case "project.get" -> {fields(args);yield assets.snapshot();}
            case "project.validate" -> {fields(args,"project");yield SecureJson.newMapper().valueToTree(assets.validate(args.get("project")));}
            case "project.replace" -> {
                fields(args,"expectedRevision","project"); JsonNode revision=args.get("expectedRevision");
                if(!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue()<0 || revision.longValue()>CommonAssets.MAX_REVISION) throw new IllegalArgumentException("Invalid expected revision");
                yield assets.replace(revision.longValue(),args.get("project"));
            }
            case "project.history" -> {fields(args);yield assets.history();}
            case "project.undo", "project.redo" -> {
                fields(args,"expectedRevision");JsonNode r=args.get("expectedRevision");if(!r.isIntegralNumber()||!r.canConvertToLong()||r.longValue()<0||r.longValue()>CommonAssets.MAX_REVISION)throw new IllegalArgumentException("Invalid revision");
                yield operation.equals("project.undo")?assets.undo(r.longValue()):assets.redo(r.longValue());
            }
            case "asset.get" -> {fields(args,"id"); if(!args.get("id").isTextual())throw new IllegalArgumentException("Invalid asset id");yield assets.asset(args.get("id").asText());}
            case "asset.resolve" -> {fields(args,"id"); if(!args.get("id").isTextual())throw new IllegalArgumentException("Invalid asset id");yield assets.executableAsset(args.get("id").asText());}
            default -> throw new IllegalArgumentException("Unsupported operation");
        };
    }
    private static void fields(JsonNode args,String... names){Set<String> keys=Set.of(names);if(args.size()!=keys.size())throw new IllegalArgumentException("Invalid argument fields");args.fieldNames().forEachRemaining(k->{if(!keys.contains(k))throw new IllegalArgumentException("Unknown argument field");});}
}
