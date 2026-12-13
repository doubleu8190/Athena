package com.athena.sandbox;

import com.athena.common.enums.SandboxMode;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import java.util.Objects;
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

    private final SandboxProperties sandboxProperties;
    private final LocalProcessSandboxClient localClient;
    private final RemoteHttpSandboxClient remoteClient;

    @Autowired
    public DelegatingSandboxExecutionClient(
            SandboxProperties sandboxProperties,
            SkillProperties skillProperties,
            OkHttpClient okHttpClient) {
        this.sandboxProperties =
                Objects.requireNonNull(sandboxProperties, "sandboxProperties must not be null");
        SkillProperties requiredSkillProperties =
                Objects.requireNonNull(skillProperties, "skillProperties must not be null");
        this.localClient =
                new LocalProcessSandboxClient(this.sandboxProperties, requiredSkillProperties);
        this.remoteClient = new RemoteHttpSandboxClient(this.sandboxProperties, okHttpClient);
    }

    @Override
    public boolean isRemote() {
        return sandboxProperties.getMode() == SandboxMode.REMOTE;
    }

    @Override
    public boolean isIsolatedRuntimeAvailable() {
        if (!isRemote()) {
            return false;
        }
        String endpoint = sandboxProperties.getEndpoint();
        String authToken = sandboxProperties.getAuthToken();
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
