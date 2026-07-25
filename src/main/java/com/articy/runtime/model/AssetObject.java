package com.articy.runtime.model;

public class AssetObject extends ArticyObject {
    private String assetRef;
    private String category;
    private String filename;
    private String originalSource;

    public String getAssetRef() {
        return assetRef;
    }

    public void setAssetRef(String assetRef) {
        this.assetRef = assetRef;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getFilename() {
        return filename;
    }

    public void setFilename(String s) {
        this.filename = s;
    }

    public String getOriginalSource() {
        return originalSource;
    }

    public void setOriginalSource(String s) {
        this.originalSource = s;
    }

    @Override
    protected Object getUniversalProperty(String name) {
        if ("AssetRef".equals(name)) return assetRef;
        if ("Category".equals(name)) return category;
        if ("Filename".equals(name)) return filename;
        return super.getUniversalProperty(name);
    }

    @Override
    protected boolean setUniversalProperty(String name, Object value) {
        if ("AssetRef".equals(name)) {
            assetRef = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("Category".equals(name)) {
            category = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("Filename".equals(name)) {
            filename = value != null ? String.valueOf(value) : null;
            return true;
        }
        return super.setUniversalProperty(name, value);
    }
}
