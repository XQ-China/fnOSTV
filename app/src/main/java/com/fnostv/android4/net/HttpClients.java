package com.fnostv.android4.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionSpec;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.TlsVersion;

/** 统一的 HTTP 客户端构造：需要时允许自签名/异常证书（NAS 常见）。 */
public final class HttpClients {
    private HttpClients() {
    }

    public static OkHttpClient.Builder builder(boolean trustAllCertificates) {
        return builder(trustAllCertificates, "");
    }

    /**
     * @param cookieHeader 非空时给每个请求（含 WebSocket 握手）补上 Cookie 头，
     *                     用于飞牛安全访问码（os-access-code）会话。
     */
    public static OkHttpClient.Builder builder(boolean trustAllCertificates, String cookieHeader) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        if (cookieHeader != null && cookieHeader.length() > 0) {
            final String cookie = cookieHeader;
            Interceptor cookieInterceptor = new Interceptor() {
                @Override
                public Response intercept(Chain chain) throws IOException {
                    Request original = chain.request();
                    if (original.header("Cookie") != null) {
                        return chain.proceed(original);
                    }
                    return chain.proceed(original.newBuilder().header("Cookie", cookie).build());
                }
            };
            // 应用层拦截器同时覆盖普通请求和 WebSocket 握手。
            builder.addInterceptor(cookieInterceptor);
        }
        // Android 4.4 默认不启用 TLS 1.2，而飞牛远程中继只认 TLS 1.2+。
        try {
            builder.connectionSpecs(Arrays.asList(
                    new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                            .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
                            .build(),
                    ConnectionSpec.CLEARTEXT));
        } catch (Throwable ignored) {
            // 老平台异常时回退默认协商。
        }
        try {
            X509TrustManager trustManager = trustAllCertificates ? trustAllManager() : systemTrustManager();
            SSLSocketFactory socketFactory = trustAllCertificates
                    ? tls12(newTrustAllContext(trustManager).getSocketFactory())
                    : tls12((SSLSocketFactory) SSLSocketFactory.getDefault());
            builder.sslSocketFactory(socketFactory, trustManager);
            if (trustAllCertificates) {
                builder.hostnameVerifier(trustAllHostnameVerifier());
            }
        } catch (Throwable ignored) {
            // 极端情况下退回系统默认证书校验
        }
        return builder;
    }

    /** 给 HttpURLConnection / HttpsURLConnection 套上 TLS1.2 与可选的信任全部证书。 */
    public static void configUrlConnection(java.net.URLConnection connection, boolean trustAllCertificates) {
        if (!(connection instanceof HttpsURLConnection)) {
            return;
        }
        HttpsURLConnection https = (HttpsURLConnection) connection;
        try {
            X509TrustManager trustManager = trustAllCertificates ? trustAllManager() : systemTrustManager();
            SSLSocketFactory socketFactory = trustAllCertificates
                    ? tls12(newTrustAllContext(trustManager).getSocketFactory())
                    : tls12((SSLSocketFactory) SSLSocketFactory.getDefault());
            https.setSSLSocketFactory(socketFactory);
            if (trustAllCertificates) {
                https.setHostnameVerifier(trustAllHostnameVerifier());
            }
        } catch (Throwable ignored) {
            // 保持系统默认
        }
    }

    private static SSLContext newTrustAllContext(X509TrustManager trustManager)
            throws NoSuchAlgorithmException, KeyManagementException {
        SSLContext context;
        try {
            context = SSLContext.getInstance("TLSv1.2");
        } catch (Throwable ignored) {
            context = SSLContext.getInstance("TLS");
        }
        context.init(null, new TrustManager[]{trustManager}, new SecureRandom());
        return context;
    }

    private static X509TrustManager trustAllManager() {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }

    private static X509TrustManager systemTrustManager() throws Exception {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager) {
                return (X509TrustManager) manager;
            }
        }
        throw new NoSuchAlgorithmException("no X509TrustManager");
    }

    private static HostnameVerifier trustAllHostnameVerifier() {
        return new HostnameVerifier() {
            @Override
            public boolean verify(String hostname, SSLSession session) {
                return true;
            }
        };
    }

    /** 包装 SSLSocketFactory，强制把 TLS 1.2 放进协商列表（Android 4.4 默认不含）。 */
    public static SSLSocketFactory tls12(SSLSocketFactory delegate) {
        if (delegate == null) {
            return null;
        }
        return new Tls12SocketFactory(delegate);
    }

    private static Socket enableTls12(Socket socket) {
        if (!(socket instanceof SSLSocket)) {
            return socket;
        }
        SSLSocket ssl = (SSLSocket) socket;
        try {
            String[] supported = ssl.getSupportedProtocols();
            List<String> wanted = new ArrayList<String>();
            for (String candidate : new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"}) {
                for (String item : supported) {
                    if (candidate.equalsIgnoreCase(item)) {
                        wanted.add(item);
                        break;
                    }
                }
            }
            if (wanted.size() > 0) {
                ssl.setEnabledProtocols(wanted.toArray(new String[0]));
            }
        } catch (Throwable ignored) {
            // 保持原样
        }
        return ssl;
    }

    private static final class Tls12SocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        Tls12SocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return enableTls12(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return enableTls12(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return enableTls12(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return enableTls12(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return enableTls12(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return enableTls12(delegate.createSocket(address, port, localAddress, localPort));
        }
    }
}
