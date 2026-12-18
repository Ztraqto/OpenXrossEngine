package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.ztraqto.openxross.core.security.SecureJson;
import java.io.IOException;
import java.util.*;

/** Engine-neutral asset catalog and optimistic project editing. All returned JSON is detached. */
public final class CommonAssets {
    public static final long MAX_REVISION = 9007199254740991L;
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final ObjectMapper JSON = SecureJson.newMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Map<String, Type> types;
    private ObjectNode project;
    private final Deque<ObjectNode> undo=new ArrayDeque<>(),redo=new ArrayDeque<>();
    public record Diagnostic(String assetId, String code, String message) {}
    private record Type(String owner, String id, int version, AssetSchema schema, JsonNode ui) {}
    public CommonAssets(String projectId) { this(projectId,new TreeMap<>()); }
    private CommonAssets(String projectId,Map<String,Type> types) {
        this.types=types;
        id(projectId);
        project = JSON.createObjectNode().put("schemaVersion",1).put("projectId",projectId).put("revision",0);
        project.putArray("assets");
    }
    /** Restore a validated snapshot without manufacturing an edit revision. */
    public static CommonAssets restore(JsonNode snapshot) {
        structure(snapshot); CommonAssets model=new CommonAssets(snapshot.path("projectId").asText());
        model.project=((ObjectNode)snapshot).deepCopy(); return model;
    }
    public static void id(String id) { if (id == null || !id.matches("[a-z][a-z0-9_.-]{0,95}")) throw new IllegalArgumentException("Invalid identifier"); }
    public synchronized void register(String owner, String typeId, int version, AssetSchema schema, JsonNode ui) {
        id(owner); id(typeId); Objects.requireNonNull(schema); Objects.requireNonNull(ui);
        portable(ui,65536);
        if (version < 1) throw new IllegalArgumentException("Invalid descriptor");
        synchronized(types) {
        String key = typeId + "@" + version;
        if (types.containsKey(key)) throw new IllegalStateException("Type already registered: " + key);
        if (types.values().stream().filter(t -> t.owner.equals(owner)).count() >= 64) throw new IllegalStateException("Owner type catalog full");
        if (types.size() >= 1024) throw new IllegalStateException("Type catalog full");
        types.put(key,new Type(owner,typeId,version,schema,ui.deepCopy()));
        }
    }
    public synchronized void unregisterOwner(String owner) { id(owner); synchronized(types) { types.values().removeIf(t -> t.owner.equals(owner)); } }
    public synchronized ArrayNode catalog() {
        ArrayNode result = JSON.createArrayNode();
        synchronized(types) { for (Type t : types.values()) { ObjectNode n = result.addObject().put("owner",t.owner).put("type",t.id).put("typeVersion",t.version); n.set("schema",t.schema.json()); n.set("ui",t.ui.deepCopy()); }}
        return result;
    }
    /** Compact discovery and bounded single-descriptor retrieval for MCP transports. */
    public synchronized ArrayNode typeIndex(){
        ArrayNode out=JSON.createArrayNode();synchronized(types){for(Type t:types.values())out.addObject().put("owner",t.owner).put("type",t.id).put("typeVersion",t.version);}return out;
    }
    public synchronized ObjectNode type(String id,int version){
        CommonAssets.id(id);if(version<1)throw new IllegalArgumentException("Invalid type version");
        synchronized(types){Type t=types.get(id+"@"+version);if(t==null)throw new IllegalArgumentException("Type not registered");ObjectNode out=JSON.createObjectNode().put("owner",t.owner).put("type",t.id).put("typeVersion",t.version);out.set("schema",t.schema.json());out.set("ui",t.ui.deepCopy());return out;}
    }
    /** Atomic detached project and type catalog for consistent runtime compilation. */
    public synchronized CommonAssets copy() {
        CommonAssets copy = new CommonAssets(project.path("projectId").asText());
        copy.project = project.deepCopy(); synchronized(types) {copy.types.putAll(types);} return copy;
    }
    /** Independent project state sharing the live extension catalog. */
    public synchronized CommonAssets newProject(String projectId) { return new CommonAssets(projectId,types); }
    public synchronized CommonAssets newProject(JsonNode snapshot) {
        structure(snapshot); CommonAssets model=new CommonAssets(snapshot.path("projectId").asText(),types);model.project=((ObjectNode)snapshot).deepCopy();return model;
    }
    public synchronized ObjectNode snapshot() { return project.deepCopy(); }
    public static ObjectNode parse(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Project exceeds byte limit");
        JsonNode value = JSON.readTree(bytes);
        structure(value);
        return (ObjectNode)value;
    }
    public synchronized ObjectNode replace(long expectedRevision, JsonNode candidate) {
        candidate=candidate.deepCopy();
        structure(candidate);
        if (expectedRevision != project.path("revision").longValue() || candidate.path("revision").longValue() != expectedRevision) throw new IllegalStateException("Revision conflict");
        if (!candidate.path("projectId").equals(project.path("projectId"))) throw new IllegalArgumentException("Project identity changed");
        if (expectedRevision >= MAX_REVISION) throw new IllegalStateException("Revision exhausted");
        undo.addLast(project.deepCopy());redo.clear();
        project = ((ObjectNode)candidate).deepCopy().put("revision",expectedRevision + 1);
        trimHistory();
        return snapshot();
    }
    /** Undo/redo are new edits; revision numbers never go backwards. History is session-local. */
    public synchronized ObjectNode undo(long expectedRevision){return historyEdit(expectedRevision,true);}
    public synchronized ObjectNode redo(long expectedRevision){return historyEdit(expectedRevision,false);}
    private ObjectNode historyEdit(long expectedRevision,boolean backwards){
        if(expectedRevision!=project.path("revision").longValue())throw new IllegalStateException("Revision conflict");
        if(expectedRevision>=MAX_REVISION)throw new IllegalStateException("Revision exhausted");
        Deque<ObjectNode> source=backwards?undo:redo,target=backwards?redo:undo;
        if(source.isEmpty())throw new IllegalStateException("History unavailable");
        ObjectNode restored=source.removeLast();target.addLast(project.deepCopy());project=restored.put("revision",expectedRevision+1);trimHistory();return snapshot();
    }
    public synchronized ObjectNode history(){
        ObjectNode out=JSON.createObjectNode();var u=out.putArray("undoRevisions");undo.forEach(p->u.add(p.path("revision").longValue()));var r=out.putArray("redoRevisions");redo.forEach(p->r.add(p.path("revision").longValue()));return out;
    }
    private void trimHistory(){
        long bytes=0;for(ObjectNode p:undo)bytes+=p.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;for(ObjectNode p:redo)bytes+=p.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        while(bytes>8L*1024*1024||undo.size()+redo.size()>32){ObjectNode removed=!undo.isEmpty()?undo.removeFirst():redo.removeFirst();bytes-=removed.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;}
    }
    public synchronized List<Diagnostic> validate(JsonNode candidate) {
        candidate=candidate.deepCopy();
        structure(candidate);
        List<Diagnostic> out = new ArrayList<>();
        Map<String,Type> catalog; synchronized(types){catalog=new TreeMap<>(types);}
        for (JsonNode asset : candidate.get("assets")) {
            String assetId = asset.get("id").asText(); Type t = catalog.get(asset.get("type").asText() + "@" + asset.get("typeVersion").asInt());
            if (t == null) out.add(new Diagnostic(assetId,"unsupported_type","Type/version is not registered"));
            else {
                for (String error : t.schema.validate(asset.get("data"))) out.add(new Diagnostic(assetId,"invalid_data",error));
                references(t.schema.json(),asset.get("data"),asset,candidate,out);
            }
        }
        return List.copyOf(out);
    }
    private static void references(JsonNode schema, JsonNode value, JsonNode source, JsonNode project, List<Diagnostic> out) {
        if(schema.has("assetType") && value.isTextual()) {
            String id=value.asText(),sourceId=source.get("id").asText();boolean declared=false;JsonNode target=null;
            for(JsonNode r:source.get("references"))if(r.asText().equals(id))declared=true;
            for(JsonNode a:project.get("assets"))if(a.get("id").asText().equals(id))target=a;
            if(!declared || target==null || !target.path("type").asText().equals(schema.get("assetType").asText())) out.add(new Diagnostic(sourceId,"invalid_reference","Missing, undeclared or incompatible asset reference"));
        }
        if(value.isObject())value.fields().forEachRemaining(e->{JsonNode child=schema.path("properties").get(e.getKey());if(child!=null)references(child,e.getValue(),source,project,out);});
        if(value.isArray() && schema.has("items"))for(JsonNode item:value)references(schema.get("items"),item,source,project,out);
    }
    public synchronized JsonNode asset(String assetId) {
        id(assetId);
        for (JsonNode a : project.get("assets")) if (a.get("id").asText().equals(assetId)) return a.deepCopy();
        throw new IllegalArgumentException("Asset not found");
    }
    public synchronized JsonNode executableAsset(String assetId) {
        id(assetId);
        List<Diagnostic> errors = validate(project);
        if (!errors.isEmpty()) throw new IllegalStateException("Project has validation diagnostics");
        for (JsonNode a : project.get("assets")) if (a.get("id").asText().equals(assetId)) return a.deepCopy();
        throw new IllegalArgumentException("Asset not found");
    }
    private static void exact(JsonNode n, Set<String> keys) {
        if (n == null || !n.isObject() || n.size() != keys.size()) throw new IllegalArgumentException("Invalid object fields");
        n.fieldNames().forEachRemaining(k -> { if (!keys.contains(k)) throw new IllegalArgumentException("Unknown field: " + k); });
    }
    private static void integer(JsonNode n, long min, long max) { if (n == null || !n.isIntegralNumber() || !n.canConvertToLong() || n.longValue()<min || n.longValue()>max) throw new IllegalArgumentException("Invalid integer"); }
    private static void identifier(JsonNode n) { if (n == null || !n.isTextual()) throw new IllegalArgumentException("Invalid identifier"); id(n.asText()); }
    public static void structure(JsonNode root) {
        exact(root,Set.of("schemaVersion","projectId","revision","assets"));
        integer(root.get("schemaVersion"),1,1); identifier(root.get("projectId")); integer(root.get("revision"),0,MAX_REVISION);
        JsonNode assets = root.get("assets"); if (!assets.isArray() || assets.size()>1024) throw new IllegalArgumentException("Invalid assets array");
        Set<String> ids = new HashSet<>();
        for (JsonNode a : assets) {
            exact(a,Set.of("id","type","typeVersion","data","references")); identifier(a.get("id")); identifier(a.get("type")); integer(a.get("typeVersion"),1,Integer.MAX_VALUE);
            if (!ids.add(a.get("id").asText())) throw new IllegalArgumentException("Duplicate asset id");
            if (!a.get("references").isArray() || a.get("references").size()>128) throw new IllegalArgumentException("Invalid references");
            Set<String> refs = new HashSet<>(); for (JsonNode ref : a.get("references")) { identifier(ref); if (!refs.add(ref.asText())) throw new IllegalArgumentException("Duplicate reference"); }
        }
        for (JsonNode a : assets) for (JsonNode ref : a.get("references")) if (!ids.contains(ref.asText())) throw new IllegalArgumentException("Dangling reference");
        bounded(root,0);
        try { if (JSON.writeValueAsBytes(root).length > MAX_BYTES) throw new IllegalArgumentException("Project exceeds byte limit"); } catch (IOException e) { throw new IllegalArgumentException("Invalid JSON",e); }
    }
    /** Validate the portable JSON domain and encoded size for extension descriptors. */
    public static void portable(JsonNode value,int maxBytes) {
        Objects.requireNonNull(value);bounded(value,0);
        try { if(JSON.writeValueAsBytes(value).length>maxBytes)throw new IllegalArgumentException("JSON byte limit"); }
        catch(IOException e){throw new IllegalArgumentException("Invalid JSON",e);}
    }
    private static void unicode(String s){
        for(int i=0;i<s.length();i++){char c=s.charAt(i);if(Character.isHighSurrogate(c)){if(++i>=s.length()||!Character.isLowSurrogate(s.charAt(i)))throw new IllegalArgumentException("Invalid Unicode scalar");}else if(Character.isLowSurrogate(c))throw new IllegalArgumentException("Invalid Unicode scalar");}
    }
    private static void bounded(JsonNode n,int depth) {
        if (depth > 64) throw new IllegalArgumentException("JSON depth limit");
        if(n.isTextual())unicode(n.textValue());
        if(n.isObject())n.fieldNames().forEachRemaining(CommonAssets::unicode);
        if(!(n.isContainerNode()||n.isTextual()||n.isNumber()||n.isBoolean()||n.isNull()))throw new IllegalArgumentException("Non-JSON node");
        if (n.isNumber() && (!Double.isFinite(n.doubleValue()) || (n.isIntegralNumber() && (!n.canConvertToLong() || Math.abs(n.doubleValue()) > MAX_REVISION)))) throw new IllegalArgumentException("Nonportable number");
        if (n.isContainerNode()) n.elements().forEachRemaining(child -> bounded(child,depth+1));
    }
}
