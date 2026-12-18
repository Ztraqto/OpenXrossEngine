package com.ztraqto.openxross.api.plugin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;


@JsonIgnoreProperties(ignoreUnknown = true)
public class PluginMeta {
    private String id;
    private String name;
    private String version;
    private String main;
    private String description;
    private String[] authors;
    private boolean runtimeOverwrite;
    private int batonProtocol;
    private long batonDrainTimeoutMillis = 30_000L;
    private String[] batonOwnedPackages = new String[0];
    public String[] getBatonOwnedPackages() { return batonOwnedPackages.clone(); }
    public void setBatonOwnedPackages(String[] value) { batonOwnedPackages = value == null ? new String[0] : value.clone(); }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public String getMain() { return main; }
    public void setMain(String main) { this.main = main; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String[] getAuthors() { return authors == null ? new String[0] : authors.clone(); }
    public void setAuthors(String[] authors) { this.authors = authors == null ? null : authors.clone(); }
    public boolean isRuntimeOverwrite() { return runtimeOverwrite; }
    public void setRuntimeOverwrite(boolean runtimeOverwrite) { this.runtimeOverwrite = runtimeOverwrite; }
    public int getBatonProtocol() { return batonProtocol; }
    public void setBatonProtocol(int value) { batonProtocol = value; }
    public long getBatonDrainTimeoutMillis() { return batonDrainTimeoutMillis; }
    public void setBatonDrainTimeoutMillis(long value) { batonDrainTimeoutMillis = value; }

}
