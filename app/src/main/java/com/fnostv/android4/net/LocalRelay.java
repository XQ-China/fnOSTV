package com.fnostv.android4.net;

import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.Locale;

/**
 * 本地中转：VLC 只跟 127.0.0.1 说话（明文 http），真正的 https + mode=relay cookie
 * 由安卓这侧的 HttpsURLConnection（TLS1.2 + trustAll）去拉。
 * 4.4 上 VLC 3.1 对远程 https 中继兼容差（证书、cookie、206 处理），走代理最稳。
 */
public final class LocalRelay {

    private static final String TAG = "LocalRelay";
    private static ServerSocket serverSocket;
    private static volatile int port = -1;
    private static volatile boolean running;

    private LocalRelay() {
    }

    /** 起代理，返回端口；失败返回 -1。 */
    public static synchronized int ensureStarted() {
        if (port > 0 && running) {
            return port;
        }
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", 0));
            serverSocket = ss;
            port = ss.getLocalPort();
            running = true;
            Thread acceptor = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (running) {
                        try {
                            final Socket socket = serverSocket.accept();
                            Thread worker = new Thread(new Runnable() {
                                @Override
                                public void run() {
                                    handle(socket);
                                }
                            }, "relay-conn");
                            worker.setDaemon(true);
                            worker.start();
                        } catch (Exception e) {
                            if (!running) {
                                break;
                            }
                        }
                    }
                }
            }, "relay-accept");
            acceptor.setDaemon(true);
            acceptor.start();
            Log.i(TAG, "local relay on 127.0.0.1:" + port);
        } catch (Throwable e) {
            Log.e(TAG, "relay start failed " + e);
            port = -1;
            running = false;
        }
        return port;
    }

    /** 把远端地址包成 http://127.0.0.1:port/r?u=<encoded> */
    public static String wrap(String originUrl) {
        int p = ensureStarted();
        if (p <= 0 || originUrl == null) {
            return originUrl;
        }
        try {
            return "http://127.0.0.1:" + p + "/r?u=" + URLEncoder.encode(originUrl, "UTF-8");
        } catch (Throwable e) {
            return originUrl;
        }
    }

    private static void handle(Socket socket) {
        InputStream rawIn = null;
        OutputStream out = null;
        HttpURLConnection conn = null;
        try {
            socket.setSoTimeout(30000);
            rawIn = socket.getInputStream();
            out = socket.getOutputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(rawIn, "UTF-8"));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                return;
            }
            String range = null;
            String line;
            while ((line = reader.readLine()) != null && line.length() > 0) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("range:")) {
                    range = line.substring(6).trim();
                }
            }
            String[] parts = requestLine.split(" ");
            String target = null;
            if (parts.length >= 2) {
                String path = parts[1];
                int qi = path.indexOf("?u=");
                if (qi >= 0) {
                    target = URLDecoder.decode(path.substring(qi + 3), "UTF-8");
                }
            }
            if (target == null) {
                writeSimple(out, 400, "no target");
                return;
            }

            URL url = new URL(target);
            conn = (HttpURLConnection) url.openConnection();
            HttpClients.configUrlConnection(conn, true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            String cookie = RelayCookies.get();
            if (cookie.length() > 0) {
                conn.setRequestProperty("Cookie", cookie);
            }
            conn.setRequestProperty("User-Agent", "fnOSTV-local-relay");
            conn.setRequestProperty("Accept", "*/*");
            if (range != null) {
                conn.setRequestProperty("Range", range);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) {
                Log.w(TAG, "upstream " + code + " for " + target);
                writeSimple(out, code >= 400 ? code : 502, "upstream " + code);
                return;
            }

            String type = conn.getContentType();
            boolean playlist = target.contains(".m3u8")
                    || (type != null && type.toLowerCase(Locale.US).contains("mpegurl"));
            InputStream body = conn.getInputStream();

            if (playlist) {
                String text = readAll(body);
                body.close();
                String rewritten = rewritePlaylist(text, url);
                byte[] bytes = rewritten.getBytes("UTF-8");
                StringBuilder sb = new StringBuilder();
                sb.append("HTTP/1.1 200 OK\r\n");
                sb.append("Content-Type: application/vnd.apple.mpegurl\r\n");
                sb.append("Content-Length: ").append(bytes.length).append("\r\n");
                sb.append("Connection: close\r\n\r\n");
                out.write(sb.toString().getBytes("UTF-8"));
                out.write(bytes);
                out.flush();
                Log.i(TAG, "playlist relayed " + target);
                return;
            }

            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content" : " OK").append("\r\n");
            head.append("Content-Type: ").append(type != null ? type : "application/octet-stream").append("\r\n");
            long length = conn.getContentLength();
            if (length > 0) {
                head.append("Content-Length: ").append(length).append("\r\n");
            }
            String contentRange = conn.getHeaderField("Content-Range");
            if (contentRange != null) {
                head.append("Content-Range: ").append(contentRange).append("\r\n");
            }
            head.append("Accept-Ranges: bytes\r\n");
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes("UTF-8"));
            out.flush();

            byte[] buffer = new byte[8192];
            int n;
            long total = 0;
            while ((n = body.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                total += n;
                if (total % 262144 == 0) {
                    out.flush();
                }
            }
            out.flush();
            body.close();
            Log.i(TAG, "stream relayed " + code + " bytes=" + total + " target=" + target);
        } catch (Throwable e) {
            Log.w(TAG, "relay handle error " + e);
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (rawIn != null) {
                    rawIn.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** m3u8 里的相对分片地址改写成经过本代理的绝对地址。 */
    private static String rewritePlaylist(String text, URL base) {
        StringBuilder sb = new StringBuilder();
        String[] lines = text.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.length() == 0 || trimmed.startsWith("#")) {
                sb.append(line).append('\n');
                continue;
            }
            try {
                URL absolute = new URL(base, trimmed);
                sb.append(wrap(absolute.toString())).append('\n');
            } catch (Throwable e) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int n;
        while ((n = in.read(buffer)) > 0) {
            bytes.write(buffer, 0, n);
        }
        return bytes.toString("UTF-8");
    }

    private static void writeSimple(OutputStream out, int code, String message) {
        try {
            String body = message;
            String head = "HTTP/1.1 " + code + " Error\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + body.getBytes("UTF-8").length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes("UTF-8"));
            out.write(body.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable ignored) {
        }
    }
}
