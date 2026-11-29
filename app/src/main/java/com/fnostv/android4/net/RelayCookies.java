package com.fnostv.android4.net;

/** 当前连接使用的安全访问码会话 cookie（os-access-code），供不走 OkHttp 的下载器共享。 */
public final class RelayCookies {
    private static volatile String cookie = "";

    private RelayCookies() {
    }

    public static String get() {
        return cookie;
    }

    public static void set(String value) {
        cookie = value == null ? "" : value;
    }
}
