package com.fnostv.android4.config;

import org.json.JSONException;
import org.json.JSONObject;

public final class ServerProfile {
    public final int schemaVersion;
    public final String baseUrl;
    public final String username;
    public final String password;
    public final boolean autoLogin;
    public final boolean trustSslErrors;
    /** 飞牛远程访问（FN Connect）的安全访问码，留空表示内网直连。 */
    public final String accessCode;

    public ServerProfile(String baseUrl, String username, String password, boolean autoLogin, boolean trustSslErrors) {
        this(1, baseUrl, username, password, autoLogin, trustSslErrors, "");
    }

    public ServerProfile(String baseUrl, String username, String password, boolean autoLogin,
                         boolean trustSslErrors, String accessCode) {
        this(2, baseUrl, username, password, autoLogin, trustSslErrors, accessCode);
    }

    private ServerProfile(int schemaVersion, String baseUrl, String username, String password,
                          boolean autoLogin, boolean trustSslErrors, String accessCode) {
        this.schemaVersion = schemaVersion;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.autoLogin = autoLogin;
        this.trustSslErrors = trustSslErrors;
        this.accessCode = accessCode == null ? "" : accessCode.trim();
    }

    public boolean isReady() {
        return ProfileValidator.validate(this).isValid();
    }

    /** 是否使用飞牛远程访问（FN Connect）通道。 */
    public boolean isFnConnect() {
        return accessCode.length() > 0;
    }

    /** 服务器地址去掉协议前缀，供设置页展示（例如 10.0.0.40:5666）。 */
    public String hostPort() {
        int index = baseUrl.indexOf("://");
        return index < 0 ? baseUrl : baseUrl.substring(index + 3);
    }

    /** 当前地址是否使用 HTTPS。 */
    public boolean useHttps() {
        return baseUrl.startsWith("https://");
    }

    public static final String FN_DOMAIN_SUFFIX = ".fnos.net";

    /** 看起来像飞牛远程 ID（如 fnnas-102）：以字母开头，只含字母数字和短横。 */
    public static boolean looksLikeFnId(String value) {
        if (value == null) {
            return false;
        }
        String text = value.trim();
        if (text.length() == 0 || text.length() > 64) {
            return false;
        }
        if (text.indexOf('.') >= 0 || text.indexOf(':') >= 0 || text.indexOf('/') >= 0) {
            return false;
        }
        if (!Character.isLetter(text.charAt(0))) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '-')) {
                return false;
            }
        }
        return true;
    }

    /**
     * 从输入里提取飞牛 ID：同时接受 "fnnas-102" 和 "fnnas-102:5666"（顺手带端口的写法，
     * 端口对远程域名无意义，直接忽略）。不像 ID 时返回 null。
     */
    public static String fnIdOf(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        if (text.length() == 0 || text.indexOf('/') >= 0) {
            return null;
        }
        int colon = text.lastIndexOf(':');
        if (colon >= 0) {
            String host = text.substring(0, colon);
            String port = text.substring(colon + 1);
            if (!isAllDigits(port)) {
                return null;
            }
            return looksLikeFnId(host) ? host : null;
        }
        return looksLikeFnId(text) ? text : null;
    }

    private static boolean isAllDigits(String value) {
        if (value == null || value.length() == 0) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** 是否飞牛远程域名族地址。 */
    public boolean isFnRemote() {
        String host = hostPort().toLowerCase();
        return host.endsWith(FN_DOMAIN_SUFFIX) || host.endsWith(".5ddd.com");
    }

    /** 设置页展示用：远程地址只显示飞牛 ID（fnnas-102），内网仍显示 IP:端口。 */
    public String displayHost() {
        String hostPortValue = hostPort();
        String lower = hostPortValue.toLowerCase();
        if (lower.endsWith(FN_DOMAIN_SUFFIX)) {
            return hostPortValue.substring(0, hostPortValue.length() - FN_DOMAIN_SUFFIX.length());
        }
        if (lower.endsWith(".5ddd.com")) {
            return hostPortValue.substring(0, hostPortValue.length() - ".5ddd.com".length());
        }
        return hostPortValue;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject object = new JSONObject();
        object.put("schemaVersion", schemaVersion);
        object.put("baseUrl", baseUrl);
        object.put("username", username);
        object.put("password", password);
        object.put("autoLogin", autoLogin);
        object.put("trustSslErrors", trustSslErrors);
        object.put("accessCode", accessCode);
        return object;
    }

    public static ServerProfile fromJson(String value) {
        if (value == null || value.length() == 0) {
            return empty();
        }
        try {
            JSONObject object = new JSONObject(value);
            return new ServerProfile(
                    object.optInt("schemaVersion", 1),
                    object.optString("baseUrl"),
                    object.optString("username"),
                    object.optString("password"),
                    object.optBoolean("autoLogin", true),
                    object.optBoolean("trustSslErrors", false),
                    object.optString("accessCode"));
        } catch (JSONException ignored) {
            return empty();
        }
    }

    public static ServerProfile empty() {
        return new ServerProfile("", "", "", true, false, "");
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String url = raw.trim();
        if (url.length() == 0) {
            return "";
        }
        // 只填飞牛 ID（如 fnnas-102，写成 fnnas-102:5666 也认）时，自动补成 https://fnnas-102.fnos.net
        String fnId = fnIdOf(url);
        if (fnId != null) {
            return "https://" + fnId + FN_DOMAIN_SUFFIX;
        }
        // 允许只输入 "IP:端口" 或 "域名:端口"：默认补 http://，显式写了 https:// 则保留。
        if (url.startsWith("https://")) {
            String rest = stripSlashes(url.substring(8));
            String restId = fnIdOf(rest);
            if (restId != null) {
                return "https://" + restId + FN_DOMAIN_SUFFIX;
            }
            url = "https://" + rest;
        } else if (url.startsWith("http://")) {
            String rest = stripSlashes(url.substring(7));
            String restId = fnIdOf(rest);
            if (restId != null) {
                return "https://" + restId + FN_DOMAIN_SUFFIX;
            }
            url = "http://" + rest;
        } else {
            url = "http://" + stripSlashes(url);
        }
        return url;
    }

    private static String stripSlashes(String value) {
        String result = value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
