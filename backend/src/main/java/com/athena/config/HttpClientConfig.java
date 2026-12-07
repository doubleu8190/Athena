package com.athena.config;

import jakarta.annotation.PreDestroy;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 统一 OkHttp 客户端基础设施配置：共享连接池、并发调度器、公共协议常量及异常判定工具。
 */
@Configuration
public class HttpClientConfig {

    /**
     * 各 HTTP 客户端共用的纯 JSON 请求媒体类型（不附加冗余 charset 参数，避免严格网关校验失败）。
     */
    public static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json");

    private OkHttpClient sharedClient;

    /**
     * 沿异常因果链（最多 16 层，配合 IdentityHashMap 防止循环引用）识别超时类传输异常：
     * 包含 SocketTimeoutException 及消息含 "timeout" 的 InterruptedIOException（如 OkHttp callTimeout）。
     */
    public static boolean isTimeoutException(Throwable t) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = t;
        int depth = 0;
        while (current != null && depth < 16 && visited.add(current)) {
            if (current instanceof SocketTimeoutException) {
                return true;
            }
            if (current instanceof InterruptedIOException) {
                String msg = current.getMessage();
                if (msg != null && msg.toLowerCase(Locale.ROOT).contains("timeout")) {
                    return true;
                }
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 注册全应用共享的基础 OkHttpClient；各业务客户端通过 newBuilder() 派生独立的超时与重定向策略，
     * 复用同一个连接池与调度线程池，避免重复创建线程与句柄泄漏。
     */
    @Bean
    public OkHttpClient athenaOkHttpClient(AthenaProperties properties) {
        AthenaProperties.HttpClientProperties httpProps =
                properties != null ? properties.getHttpClient() : new AthenaProperties.HttpClientProperties();
        Dispatcher dispatcher = new Dispatcher();
        // 放开每主机默认 5 并发限制，避免多路 LLM / Subagent 流式请求互相排队阻塞
        dispatcher.setMaxRequests(httpProps.getMaxRequests());
        dispatcher.setMaxRequestsPerHost(httpProps.getMaxRequestsPerHost());

        this.sharedClient =
                new OkHttpClient.Builder()
                        .dispatcher(dispatcher)
                        .connectionPool(
                                new ConnectionPool(
                                        httpProps.getMaxIdleConnections(),
                                        httpProps.getKeepAliveDurationMinutes(),
                                        TimeUnit.MINUTES))
                        // 安全基线：禁止自动跟随 3xx 重定向与 HTTPS->HTTP 降级，防止凭据泄露或 SSRF 绕过
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .connectTimeout(Duration.ofSeconds(httpProps.getConnectTimeoutSeconds()))
                        .writeTimeout(Duration.ofSeconds(httpProps.getWriteTimeoutSeconds()))
                        .readTimeout(Duration.ofSeconds(httpProps.getReadTimeoutSeconds()))
                        .retryOnConnectionFailure(httpProps.isRetryOnConnectionFailure())
                        .build();
        return this.sharedClient;
    }

    @PreDestroy
    public void destroy() {
        if (sharedClient != null) {
            // 停机时显式关闭调度线程池并驱逐空闲连接池
            sharedClient.dispatcher().executorService().shutdown();
            sharedClient.connectionPool().evictAll();
        }
    }
}
