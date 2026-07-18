package com.tingfeng.webdav.client.constant;

public enum CloudProvider {
    CLOUD_123("123云盘", "https://webdav.123pan.cn/webdav", true),
    JIANGUO("坚果云", "https://dav.jianguoyun.com/dav/", true),
    CUSTOM("自定义地址", "", false);

    private final String displayName;
    private final String defaultUrl;
    private final boolean nativeWebdav;

    CloudProvider(String displayName, String defaultUrl, boolean nativeWebdav) {
        this.displayName = displayName;
        this.defaultUrl = defaultUrl;
        this.nativeWebdav = nativeWebdav;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getDefaultUrl() {
        return defaultUrl;
    }

    public boolean isNativeWebdav() {
        return nativeWebdav;
    }

    public static CloudProvider fromName(String name) {
        for (CloudProvider p : values()) {
            if (p.name().equals(name) || p.displayName.equals(name)) {
                return p;
            }
        }
        return CUSTOM;
    }
}
