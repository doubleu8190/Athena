package com.athena.sandbox;

import com.athena.config.AthenaProperties;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 沙盒执行路由客户端：根据 athena.sandbox.mode 在远程 Docker 沙盒网关与本地子进程之间分派。
 */
@Component
@Primary
public class DelegatingSandboxExecutionClient implements SandboxExecutionClient {

    private final AthenaProperties properties;
    private final LocalProcessSandboxClient localClient;
    private final RemoteHttpSandboxClient remoteClient;

    @Autowired
    public DelegatingSandboxExecutionClient(
            AthenaProperties properties, OkHttpClient okHttpClient) {
        this.properties = properties;
        this.localClient = new LocalProcessSandboxClient(properties);
        this.remoteClient = new RemoteHttpSandboxClient(properties, okHttpClient);
    }

    @Override
    public boolean isRemote() {
        String mode =
                properties.getSandbox() != null && properties.getSandbox().getMode() != null
                        ? properties.getSandbox().getMode().trim()
                        : "local";
        return "remote".equalsIgnoreCase(mode);
    }

    @Override
    public boolean isIsolatedRuntimeAvailable() {
        if (!isRemote() || properties.getSandbox() == null) {
            return false;
        }
        String endpoint = properties.getSandbox().getEndpoint();
        String authToken = properties.getSandbox().getAuthToken();
        return endpoint != null
                && !endpoint.isBlank()
                && authToken != null
                && !authToken.isBlank();
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request) {
        return isRemote() ? remoteClient.execute(request) : localClient.execute(request);
    }
}
