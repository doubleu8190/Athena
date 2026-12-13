package com.athena.config;

import com.athena.config.properties.HttpClientProperties;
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

@Configuration
public class HttpClientConfig {

    // 不附加冗余 charset 参数，避免严格网关校验失败
    public static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json");

    private OkHttpClient sharedClient;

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

    // 复用共享连接池与调度线程池，各业务客户端通过 newBuilder() 派生独立策略，避免重复创建线程与句柄泄漏
    @Bean
    public OkHttpClient athenaOkHttpClient(HttpClientProperties httpProps) {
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
                        // 禁止自动跟随 3xx 重定向与 HTTPS->HTTP 降级，防止凭据泄露或 SSRF 绕过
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
            sharedClient.dispatcher().executorService().shutdown();
            sharedClient.connectionPool().evictAll();
        }
    }
}
