package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Bounded multi-project workspace with one live, extensible type catalog. */
public final class CommonAssetWorkspace {
    private final CommonAssets catalog;
    private final Map<String,CommonAssets> projects=new TreeMap<>();
    public CommonAssetWorkspace(){catalog=BuiltinAssets.install(new CommonAssets("default"));projects.put("default",catalog);}
    public synchronized CommonAssets project(String id){CommonAssets.id(id);CommonAssets existing=projects.get(id);if(existing!=null)return existing;if(projects.size()>=64)throw new IllegalStateException("Workspace full");CommonAssets created=catalog.newProject(id);projects.put(id,created);return created;}
    public synchronized CommonAssets open(JsonNode snapshot){CommonAssets.structure(snapshot);String id=snapshot.path("projectId").asText();if(projects.containsKey(id))throw new IllegalStateException("Project already open");if(projects.size()>=64)throw new IllegalStateException("Workspace full");CommonAssets model=catalog.newProject(snapshot);projects.put(id,model);return model;}
    public synchronized List<String> projects(){return List.copyOf(projects.keySet());}
    public synchronized void close(String id){CommonAssets.id(id);if(id.equals("default"))throw new IllegalArgumentException("Default project cannot be closed");projects.remove(id);}
    /** Single transport-neutral entry point. Project operations use {projectId, arguments}. */
    public synchronized JsonNode invoke(String operation,JsonNode args){
        var json=com.ztraqto.openxross.core.security.SecureJson.newMapper();
        switch(operation){
            case "operations.describe": return new CommonAssetOperations(catalog).invoke(operation,args);
            case "workspace.list": fields(args);return json.valueToTree(projects());
            case "workspace.open": fields(args,"projectId");return project(text(args,"projectId")).snapshot();
            case "workspace.import": fields(args,"project");return open(args.get("project")).snapshot();
            case "workspace.close": fields(args,"projectId");close(text(args,"projectId"));return json.createObjectNode().put("closed",true);
            case "capabilities": fields(args);var capabilities=(com.fasterxml.jackson.databind.node.ObjectNode)new CommonAssetOperations(catalog).invoke(operation,args);capabilities.put("workspace",true).put("maxProjects",64);var operations=(com.fasterxml.jackson.databind.node.ArrayNode)capabilities.get("operations");for(String op:List.of("workspace.list","workspace.open","workspace.import","workspace.close"))operations.add(op);return capabilities;
            default: fields(args,"projectId","arguments");CommonAssets model=projects.get(text(args,"projectId"));if(model==null)throw new IllegalArgumentException("Project is not open");return new CommonAssetOperations(model).invoke(operation,args.get("arguments"));
        }
    }
    private static String text(JsonNode args,String key){if(!args.get(key).isTextual())throw new IllegalArgumentException("Expected text argument");return args.get(key).asText();}
    private static void fields(JsonNode args,String... names){Set<String> keys=Set.of(names);if(args==null||!args.isObject()||args.size()!=keys.size())throw new IllegalArgumentException("Invalid arguments");args.fieldNames().forEachRemaining(k->{if(!keys.contains(k))throw new IllegalArgumentException("Unknown argument");});}
    public CommonAssets catalog(){return catalog;}
}
