package com.athena.mcp.client;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP Streamable HTTP 内部 CA 证书加载工具（保留系统默认信任链并追加指定 CA）。
 */
final class McpTlsSupport {

    private static final Logger log = LoggerFactory.getLogger(McpTlsSupport.class);

    private McpTlsSupport() {
    }

    static SSLContext loadSslContextWithExtraCa(String caCertPath) {
        try {
            Path path = Path.of(caCertPath);
            if (!Files.isRegularFile(path)) {
                log.warn("mcp_tls_ca_cert_not_found path={}", path);
                return null;
            }
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs;
            try (InputStream in = Files.newInputStream(path)) {
                certs = cf.generateCertificates(in);
            }
            if (certs.isEmpty()) {
                return null;
            }
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            int idx = 0;
            for (Certificate cert : certs) {
                trustStore.setCertificateEntry("athena-mcp-ca-" + idx++, cert);
            }
            TrustManagerFactory customTmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            customTmf.init(trustStore);
            TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            defaultTmf.init((KeyStore) null);
            X509TrustManager customTm = firstX509TrustManager(customTmf);
            X509TrustManager defaultTm = firstX509TrustManager(defaultTmf);
            X509TrustManager combined = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException {
                    defaultTm.checkClientTrusted(chain, authType);
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException {
                    try {
                        defaultTm.checkServerTrusted(chain, authType);
                    } catch (CertificateException defaultEx) {
                        customTm.checkServerTrusted(chain, authType);
                    }
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    X509Certificate[] a = defaultTm.getAcceptedIssuers();
                    X509Certificate[] b = customTm.getAcceptedIssuers();
                    X509Certificate[] merged = new X509Certificate[a.length + b.length];
                    System.arraycopy(a, 0, merged, 0, a.length);
                    System.arraycopy(b, 0, merged, a.length, b.length);
                    return merged;
                }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{combined}, null);
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load MCP TLS CA certificate from " + caCertPath, e);
        }
    }

    private static X509TrustManager firstX509TrustManager(TrustManagerFactory tmf) {
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x509) {
                return x509;
            }
        }
        throw new IllegalStateException("No X509TrustManager available");
    }
}
