package com.pilipala.marcomovie;

/** Stable host-side boundary. Implementations must return CMS-shaped JSON, never UI. */
public interface SourceEngine {
    String home() throws Exception;

    String category(String categoryId, int page) throws Exception;

    default String category(String categoryId, int page, java.util.Map<String, String> filters)
            throws Exception {
        return category(categoryId, page);
    }

    String detail(String videoId) throws Exception;

    String search(String keyword, int page) throws Exception;

    boolean requiresExternalRuntime();

    default String homeVideos() throws Exception {
        return "{\"list\":[]}";
    }

    default String liveContent(String url) throws Exception {
        throw new java.io.IOException("此来源没有提供直播目录接口");
    }

    default String player(String flag, String id) throws Exception {
        return new org.json.JSONObject().put("parse", 0).put("url", id).toString();
    }

    default String action(String action) throws Exception {
        throw new java.io.IOException("此来源没有提供交互接口");
    }

    default boolean supportsCustomAction() {
        // Reflection sees D8-generated forwarding methods as overrides on API23.
        // Real adapters opt in explicitly; default action() is only an error stub.
        return false;
    }

    default String detailAction(String id) throws Exception {
        return detail(id);
    }

    default void close() {}

    default boolean isClosed() {
        return false;
    }
}
