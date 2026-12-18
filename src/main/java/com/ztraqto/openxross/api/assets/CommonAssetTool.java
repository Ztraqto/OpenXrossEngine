package com.ztraqto.openxross.api.assets;

import com.ztraqto.openxross.core.security.SecureJson;
import java.nio.file.*;

/** Offline project validation/export for editor integrations. Never starts the Engine. */
public final class CommonAssetTool {
    private CommonAssetTool() {}
    public static void main(String[] args) throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("Usage: CommonAssetTool <project.json>");
        byte[] bytes;try(var in=Files.newInputStream(Path.of(args[0]))){bytes=in.readNBytes(CommonAssets.MAX_BYTES+1);}
        var project=CommonAssets.parse(bytes);var assets=BuiltinAssets.install(CommonAssets.restore(project));
        var json=SecureJson.newMapper();var result=json.createObjectNode().put("protocol",1);result.set("project",assets.snapshot());result.set("diagnostics",json.valueToTree(assets.validate(project)));
        var compiled=result.putArray("compiled");if(assets.validate(project).isEmpty()){
            var adapter=new DiscordAssetAdapter(assets);
            for(var a:project.get("assets")) {var n=compiled.addObject().put("id",a.get("id").asText());String id=a.get("id").asText();
                switch(a.get("type").asText()){
                    case "discord.embed" -> n.set("discord",json.readTree(adapter.embed(id).toData().toString()));
                    case "discord.message" -> {try(var message=adapter.message(id)){n.set("discord",json.readTree(message.toData().toString()));}}
                    case "discord.command" -> n.set("discord",json.readTree(adapter.commandDefinition(id).toData().toString()));
                    default -> n.put("status","no_native_adapter");
                }
            }
        }
        System.out.write((json.writeValueAsString(result)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
