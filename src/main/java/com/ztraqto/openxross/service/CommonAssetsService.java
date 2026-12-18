package com.ztraqto.openxross.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.api.IService;
import com.ztraqto.openxross.api.assets.*;
import com.ztraqto.openxross.core.security.SecureJson;

/** Shared operation model for plugins, internal systems and future editor transports. */
public final class CommonAssetsService implements IService {
    private final CommonAssetWorkspace workspace = new CommonAssetWorkspace();
    public CommonAssetsService() {}
    public CommonAssets assets() { return workspace.catalog(); }
    public CommonAssetWorkspace workspace() { return workspace; }
    @Override public void init(XrossEngine engine) {}
    @Override public void shutdown() {}
    @Override public String getName() { return "CommonAssetsService"; }
}
