package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.JsonNode;
import com.ztraqto.openxross.core.security.SecureJson;

/** Installs the engine-independent built-in descriptors into any project model. */
public final class BuiltinAssets {
    private BuiltinAssets() {}
    public static CommonAssets install(CommonAssets assets) {
        try(var stream=BuiltinAssets.class.getResourceAsStream("/common-assets/builtin-types.json")) {
            if(stream==null)throw new IllegalStateException("Missing built-in descriptors");
            for(JsonNode t:SecureJson.newMapper().readTree(stream).get("types")) assets.register("engine.common-assets",t.get("type").asText(),t.get("typeVersion").asInt(),new AssetSchema(t.get("schema")),t.get("ui"));
            return assets;
        }catch(java.io.IOException e){throw new IllegalStateException("Invalid built-in descriptors",e);}
    }
}
