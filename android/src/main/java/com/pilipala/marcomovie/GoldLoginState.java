package com.pilipala.marcomovie;

/** Gold account protocol policy, independent of UI and network transport. */
final class GoldLoginState {
    private GoldLoginState() {}

    static boolean loginEndpoint(String path) {
        return "/anonymous/getGeeTestId".equals(path)
                || "/anonymous/user/getMobileAuthCode".equals(path)
                || "/anonymous/user/loginByMobile".equals(path);
    }

    static boolean expired(int code, String message) {
        if (code == 401) return true;
        String text = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        return text.contains("未登录") || text.contains("未登陆")
                || (text.contains("登录") || text.contains("登陆"))
                        && (text.contains("过期") || text.contains("失效"))
                || text.contains("token expired") || text.contains("invalid token");
    }

    static String status(String token, boolean expired) {
        if (token == null || token.trim().isEmpty()) return "未登录 · 手机扫码登录后解锁蓝光";
        return expired ? "登录已过期 · 请重新扫码" : "已登录";
    }

    static String checkedToken(Object value) throws java.io.IOException {
        if (!(value instanceof String)) throw new java.io.IOException("站点未返回有效登录 token");
        String token = ((String) value).trim();
        if (token.isEmpty() || "null".equalsIgnoreCase(token) || token.length() > 16384
                || token.matches("(?s).*[\\x00-\\x1f\\x7f].*"))
            throw new java.io.IOException("站点未返回有效登录 token");
        return token;
    }
}
