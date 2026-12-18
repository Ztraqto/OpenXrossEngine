package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.ztraqto.openxross.core.security.SecureJson;
import com.ztraqto.openxross.service.CommonAssetsService;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class CommonAssetsTest {
    private final ObjectMapper json=SecureJson.newMapper();
    private ObjectNode example() throws Exception { try(var in=getClass().getResourceAsStream("/common-assets/example-project.json")){ return CommonAssets.parse(in.readAllBytes()); } }
    private CommonAssets model() throws Exception {
        CommonAssets a=new CommonAssets("demo");
        try(var in=getClass().getResourceAsStream("/common-assets/builtin-types.json")) { for(JsonNode t:json.readTree(in).get("types")) a.register("engine.common-assets",t.get("type").asText(),1,new AssetSchema(t.get("schema")),t.get("ui")); }
        return a;
    }
    @Test void sharedFixtureValidatesAndRoundTrips() throws Exception {
        var a=model();var p=example();assertTrue(a.validate(p).isEmpty());assertEquals(5,a.catalog().size());
        assertEquals(1,a.replace(0,p).path("revision").asLong());assertEquals("Welcome",a.executableAsset("welcome").path("data").path("title").asText());
        assertEquals(a.snapshot().toString(),CommonAssets.parse(json.writeValueAsBytes(a.snapshot())).toString());
    }
    @Test void snapshotsAndDescriptorsAreDetached() throws Exception {
        var a=model();var p=example();a.replace(0,p);((ObjectNode)p.get("assets").get(0).get("data")).put("title","mutated");
        a.snapshot().put("revision",99);a.catalog().removeAll();assertEquals(1,a.snapshot().path("revision").asLong());assertEquals(5,a.catalog().size());assertEquals("Welcome",a.executableAsset("welcome").path("data").path("title").asText());
    }
    @Test void unknownTypesArePreservedButCannotExecute() throws Exception {
        var a=model();var p=example();((ObjectNode)p.get("assets").get(2)).put("type","custom.command");a.replace(0,p);
        assertEquals("unsupported_type",a.validate(a.snapshot()).get(0).code());assertThrows(IllegalStateException.class,()->a.executableAsset("hello"));
        a.register("plugin.test","custom.command",1,new AssetSchema(json.readTree("{\"type\":\"object\"}")),json.createObjectNode());assertTrue(a.validate(a.snapshot()).isEmpty());a.unregisterOwner("plugin.test");assertEquals(1,a.validate(a.snapshot()).size());assertEquals(3,a.snapshot().path("assets").size());
    }
    @Test void structuralErrorsDoNotCommit() throws Exception {
        var a=model();var p=example();((ArrayNode)p.get("assets").get(0).get("references")).add("missing");assertThrows(IllegalArgumentException.class,()->a.replace(0,p));assertEquals(0,a.snapshot().path("revision").asLong());
        var extra=example();extra.put("extra",1);var invalid=extra;assertThrows(IllegalArgumentException.class,()->CommonAssets.structure(invalid));
    }
    @Test void duplicateKeysTrailingTokensAndOversizeRejected() {
        assertThrows(Exception.class,()->CommonAssets.parse("{\"schemaVersion\":1,\"schemaVersion\":1}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(Exception.class,()->CommonAssets.parse("{} {}".getBytes(StandardCharsets.UTF_8)));
        assertThrows(Exception.class,()->CommonAssets.parse(new byte[CommonAssets.MAX_BYTES+1]));
    }
    @Test void competingEditsHaveExactlyOneWinner() throws Exception {
        var a=model();var p=example();var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try { Callable<Boolean> edit=()->{start.await();try{a.replace(0,p);return true;}catch(IllegalStateException e){return false;}};var one=pool.submit(edit);var two=pool.submit(edit);start.countDown();assertNotEquals(one.get(),two.get());assertEquals(1,a.snapshot().path("revision").asInt()); } finally {pool.shutdownNow();}
    }
    @Test void schemaCountsUnicodeScalarsAndRejectsUnknownKeywords() throws Exception {
        var schema=new AssetSchema(json.readTree("{\"type\":\"string\",\"maxLength\":1}"));assertTrue(schema.validate(json.getNodeFactory().textNode("🌸")).isEmpty());assertFalse(schema.validate(json.getNodeFactory().textNode("🌸x")).isEmpty());assertThrows(IllegalArgumentException.class,()->new AssetSchema(json.readTree("{\"type\":\"string\",\"pattern\":\".*\"}")));
    }
    @Test void invalidPayloadCanBeDraftButNotExecuted() throws Exception {
        var a=model();var p=example();((ObjectNode)p.get("assets").get(0).get("data")).put("color",16777216);a.replace(0,p);assertEquals("invalid_data",a.validate(a.snapshot()).get(0).code());assertThrows(IllegalStateException.class,()->a.executableAsset("welcome"));
    }
    @Test void nativeAdapterBuildsEmbedCommandAndReplyFromSameRevision() throws Exception {
        var a=model(); a.replace(0,example()); var adapter=new DiscordAssetAdapter(a);
        assertEquals("Welcome",adapter.embed("welcome").getTitle());
        assertEquals("hello",adapter.commandDefinition("hello").getName());
        assertEquals("Hello",adapter.message("reply").getContent());
        assertEquals("hello",adapter.command("hello").getName());
        var changed=a.snapshot(); ((ObjectNode)changed.get("assets").get(0).get("data")).put("title","Changed");a.replace(1,changed);
        assertEquals("Welcome",adapter.embed("welcome").getTitle());
        assertEquals("Changed",new DiscordAssetAdapter(a).embed("welcome").getTitle());
    }
    @Test void operationLayerAllowsDraftInspectionAndRejectsUnrecognizedArguments() throws Exception {
        var a=model();var ops=new CommonAssetOperations(a);var p=example();((ObjectNode)p.get("assets").get(0)).put("type","custom.embed");
        var args=json.createObjectNode().put("expectedRevision",0);args.set("project",p);ops.invoke("project.replace",args);
        assertEquals("custom.embed",ops.invoke("asset.get",json.createObjectNode().put("id","welcome")).path("type").asText());
        assertThrows(IllegalStateException.class,()->ops.invoke("asset.resolve",json.createObjectNode().put("id","welcome")));
        assertThrows(IllegalArgumentException.class,()->ops.invoke("project.get",json.createObjectNode().put("extra",true)));
        assertEquals(1,ops.invoke("capabilities",json.createObjectNode()).path("protocol").asInt());
    }
    @Test void fileStoreChecksRevisionAndRestoresUnknownAssets(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var a=model();var store=new AssetProjectStore(root);store.save(a.snapshot(),null);
        assertThrows(java.io.IOException.class,()->store.save(a.snapshot(),null));a.replace(0,example());store.save(a.snapshot(),0L);
        assertThrows(java.io.IOException.class,()->store.save(a.snapshot(),0L));assertEquals(1,store.load("demo").path("revision").asLong());
        var restored=CommonAssets.restore(store.load("demo"));assertEquals(1,restored.snapshot().path("revision").asInt());assertEquals(3,restored.validate(restored.snapshot()).size());
        assertThrows(IllegalArgumentException.class,()->store.load("../escape"));
        a.replace(1,a.snapshot());a.replace(2,a.snapshot());store.save(a.snapshot(),1L);assertEquals(3,store.load("demo").path("revision").asLong());
        assertThrows(java.io.IOException.class,()->store.save(a.snapshot(),3L));
    }
    @Test void nonportableUnicodeAndObjectNodesAreRejected() throws Exception {
        var p=example();((ObjectNode)p.get("assets").get(0).get("data")).put("description",String.valueOf((char)0xd800));assertThrows(IllegalArgumentException.class,()->CommonAssets.structure(p));
        assertThrows(IllegalArgumentException.class,()->CommonAssets.portable(new POJONode(new Object()),65536));
    }
    @Test void workspaceIsolatesEditsButSharesExtensionsAndUndoIsMonotonic() throws Exception {
        var workspace=new CommonAssetWorkspace();var demo=workspace.open(example());var other=workspace.project("other");
        demo.register("plugin.test","custom.card",1,new AssetSchema(json.readTree("{\"type\":\"object\"}")),json.createObjectNode());assertEquals(6,other.catalog().size());
        var p=demo.snapshot();((ObjectNode)p.get("assets").get(0).get("data")).put("title","Changed");demo.replace(0,p);assertEquals(0,other.snapshot().path("revision").asInt());
        demo.undo(1);assertEquals(2,demo.snapshot().path("revision").asInt());assertEquals("Welcome",demo.asset("welcome").path("data").path("title").asText());
        demo.redo(2);assertEquals(3,demo.snapshot().path("revision").asInt());assertEquals("Changed",demo.asset("welcome").path("data").path("title").asText());
        assertThrows(IllegalStateException.class,()->demo.undo(1));workspace.catalog().unregisterOwner("plugin.test");assertEquals(5,other.catalog().size());
        workspace.close("demo");assertFalse(workspace.projects().contains("demo"));
    }
    @Test void workspaceOperationRoutingAndHistoryBounds() throws Exception {
        var w=new CommonAssetWorkspace();w.invoke("workspace.import",json.createObjectNode().set("project",example()));
        var args=json.createObjectNode().put("projectId","demo");args.set("arguments",json.createObjectNode());assertEquals("demo",w.invoke("project.get",args).path("projectId").asText());
        var a=w.project("demo");for(int i=0;i<40;i++)a.replace(i,a.snapshot());assertEquals(32,a.history().path("undoRevisions").size());
        assertThrows(IllegalStateException.class,()->w.open(example()));assertTrue(w.invoke("capabilities",json.createObjectNode()).path("workspace").asBoolean());
        var contract=w.invoke("operations.describe",json.createObjectNode());assertEquals(17,contract.path("operations").size());
        java.util.Set<String> names=new java.util.HashSet<>();contract.path("operations").forEach(d->names.add(d.path("operation").asText()));
        w.invoke("capabilities",json.createObjectNode()).path("operations").forEach(n->assertTrue(names.remove(n.asText())));assertTrue(names.isEmpty());
    }
    @Test void builtinServiceExistsBeforeDiscordStartup() {assertEquals(5,new CommonAssetsService().assets().catalog().size());}
    @Test void sharedValidationVectors() throws Exception {
        JsonNode vectors;try(var in=getClass().getResourceAsStream("/common-assets/validation-vectors.json")){vectors=json.readTree(in);}
        for(JsonNode c:vectors.get("schemaCases")){
            if(!c.path("schemaValid").asBoolean()){assertThrows(IllegalArgumentException.class,()->new AssetSchema(c.get("schema")));continue;}
            assertEquals(c.path("dataValid").asBoolean(),new AssetSchema(c.get("schema")).validate(c.get("data")).isEmpty(),c.toString());
        }
        for(JsonNode c:vectors.get("projectCases")){
            byte[] bytes=c.get("json").asText().getBytes(StandardCharsets.UTF_8);
            if(c.path("valid").asBoolean())assertDoesNotThrow(()->CommonAssets.parse(bytes));else assertThrows(Exception.class,()->CommonAssets.parse(bytes));
        }
    }
    @Test void boundedDiscoveryOwnerQuotaAndHistoryBytes() throws Exception {
        var a=new CommonAssets("demo");var schema=new AssetSchema(json.readTree("{\"type\":\"object\"}"));
        for(int i=0;i<64;i++)a.register("plugin.test","custom.t"+i,1,schema,json.createObjectNode());
        assertThrows(IllegalStateException.class,()->a.register("plugin.test","custom.overflow",1,schema,json.createObjectNode()));
        var ops=new CommonAssetOperations(a);assertEquals(64,ops.invoke("types.index",json.createObjectNode()).size());
        assertEquals("custom.t0",ops.invoke("types.get",json.createObjectNode().put("type","custom.t0").put("typeVersion",1)).path("type").asText());
        var p=a.snapshot();var asset=((ArrayNode)p.get("assets")).addObject().put("id","large").put("type","custom.t0").put("typeVersion",1);asset.putArray("references");asset.putObject("data").put("text","x".repeat(3*1024*1024));
        a.replace(0,p);for(int i=1;i<5;i++)a.replace(i,a.snapshot());
        assertTrue(a.history().path("undoRevisions").size()<=2);a.undo(5);assertEquals(1,a.history().path("redoRevisions").size());a.replace(6,a.snapshot());assertEquals(0,a.history().path("redoRevisions").size());
    }
}
