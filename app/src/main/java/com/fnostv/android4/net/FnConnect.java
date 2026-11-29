package com.fnostv.android4.net;

import android.util.Base64;

import com.fnostv.android4.config.ServerProfile;
import com.fnostv.android4.util.Logger;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 飞牛远程访问（FN Connect）访问码会话。
 *
 * 流程：GET {origin}/access_code_verify，带 Cookie: mode=relay 与
 * x-access-code（访问码 UTF-8 → Base64），网关回 204 并下发 os-access-code
 * 会话 cookie；之后所有 /v/api/v1 请求（含 websocket 握手）都要带这个 cookie。
 */
public final class FnConnect {
    private static final Map<String, String> GRANTS = Collections.synchronizedMap(new HashMap<String, String>());

    private FnConnect() {
    }

    /** 判断主机是否属于飞牛中继域名族（fnos.net / 5ddd.com）。 */
    public static boolean isFnConnectHost(String host) {
        String value = host == null ? "" : host.toLowerCase();
        return value.equals("fnos.net") || value.endsWith(".fnos.net")
                || value.equals("5ddd.com") || value.endsWith(".5ddd.com");
    }

    /** 取 baseUrl 的协议+主机+端口（丢弃路径），用于定位访问码网关。 */
    public static String originOf(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        int schemeEnd = baseUrl.indexOf("://");
        if (schemeEnd < 0) {
            return baseUrl;
        }
        int pathStart = baseUrl.indexOf('/', schemeEnd + 3);
        return pathStart > 0 ? baseUrl.substring(0, pathStart) : baseUrl;
    }

    /** 取得（必要时建立）访问码会话 cookie；NAS 未开安全访问码时返回空串。 */
    public static String cookieFor(ServerProfile profile) {
        if (profile == null) {
            RelayCookies.set("");
            return "";
        }
        String origin = originOf(profile.baseUrl);
        // 飞牛 ID（fnos.net 族）本身就是中继域名，不管有没有访问码，
        // 请求都得带 mode=relay，否则网关按门户页处理，播放器拿到的是网页。
        String relayCookie = isFnConnectHost(hostOf(origin)) ? "mode=relay" : "";
        if (profile.accessCode.length() == 0) {
            RelayCookies.set(relayCookie);
            return relayCookie;
        }
        String cached = GRANTS.get(origin);
        if (cached != null && cached.length() > 0) {
            RelayCookies.set(cached);
            return cached;
        }
        try {
            String cookie = verify(profile, origin);
            GRANTS.put(origin, cookie);
            RelayCookies.set(cookie);
            return cookie;
        } catch (IOException ex) {
            Logger.w("FN Connect access code verify failed: " + ex.getMessage());
            return "";
        }
    }

    /** 登录前主动建立会话（后台线程调用），失败时忽略。 */
    public static void warmUp(ServerProfile profile) {
        cookieFor(profile);
    }

    public static void clear() {
        GRANTS.clear();
    }

    /** 丢弃某个 origin 的缓存，下次请求重新验证。 */
    public static void invalidate(ServerProfile profile) {
        if (profile == null) {
            return;
        }
        GRANTS.remove(originOf(profile.baseUrl));
    }

    private static String verify(ServerProfile profile, String origin) throws IOException {
        if (origin.length() == 0) {
            throw new IOException("服务器地址为空");
        }
        String code;
        try {
            code = Base64.encodeToString(profile.accessCode.getBytes("UTF-8"), Base64.NO_WRAP);
        } catch (UnsupportedEncodingException ex) {
            throw new IOException("访问码编码失败");
        }
        OkHttpClient client = HttpClients.builder(profile.trustSslErrors)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
        boolean relay = isFnConnectHost(hostOf(origin));
        Request.Builder requestBuilder = new Request.Builder()
                .url(origin + "/access_code_verify")
                .header("x-access-code", code)
                .header("x-access-source", "web")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 4.4.2; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/87.0 Safari/537.36")
                .get();
        if (relay) {
            // 中继网关只有带 mode=relay 才回 204，否则 302 到门户页；内网不需要。
            requestBuilder.header("Cookie", "mode=relay");
        }
        Request request = requestBuilder.build();
        Response response = client.newCall(request).execute();
        try {
            int status = response.code();
            if (status < 200 || status >= 300) {
                throw new IOException("access_code_verify HTTP " + status);
            }
            StringBuilder cookie = new StringBuilder();
            for (String raw : response.headers("Set-Cookie")) {
                String pair = raw.split(";")[0].trim();
                int separator = pair.indexOf('=');
                if (separator <= 0) {
                    continue;
                }
                String name = pair.substring(0, separator).trim();
                String lower = name.toLowerCase();
                if (lower.equals("mode") || lower.equals("trim-mc-token")) {
                    continue;
                }
                if (cookie.length() > 0) {
                    cookie.append("; ");
                }
                cookie.append(pair);
            }
            if (cookie.length() == 0) {
                throw new IOException("访问码验证成功但未下发会话");
            }
            return relay ? (cookie.toString() + "; mode=relay") : cookie.toString();
        } finally {
            response.close();
        }
    }

    /** 从 origin 中取出主机名（不含协议与端口）。 */
    private static String hostOf(String origin) {
        int schemeEnd = origin.indexOf("://");
        if (schemeEnd < 0) {
            return origin;
        }
        String rest = origin.substring(schemeEnd + 3);
        int pathStart = rest.indexOf('/');
        if (pathStart >= 0) {
            rest = rest.substring(0, pathStart);
        }
        int colon = rest.lastIndexOf(':');
        if (colon >= 0) {
            String portPart = rest.substring(colon + 1);
            boolean numeric = portPart.length() > 0;
            for (int i = 0; i < portPart.length(); i++) {
                if (!Character.isDigit(portPart.charAt(i))) {
                    numeric = false;
                    break;
                }
            }
            if (numeric) {
                rest = rest.substring(0, colon);
            }
        }
        return rest;
    }
}
