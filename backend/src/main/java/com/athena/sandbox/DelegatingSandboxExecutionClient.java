package com.athena.sandbox;

import com.athena.common.CommonUtils;
import com.athena.common.enums.SandboxMode;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.properties.SandboxProperties;
import com.athena.config.properties.SkillProperties;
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

    private final SandboxProperties sandboxProperties;
    private final LocalProcessSandboxClient localClient;
    private final RemoteHttpSandboxClient remoteClient;

    @Autowired
    public DelegatingSandboxExecutionClient(
            SandboxProperties sandboxProperties,
            SkillProperties skillProperties,
            OkHttpClient okHttpClient) {
        this.sandboxProperties = sandboxProperties;
        this.localClient = new LocalProcessSandboxClient(sandboxProperties, skillProperties);
        this.remoteClient = new RemoteHttpSandboxClient(sandboxProperties, okHttpClient);
    }

    @Override
    public boolean isRemote() {
        return sandboxProperties.mode() == SandboxMode.REMOTE;
    }

    @Override
    public boolean isIsolatedRuntimeAvailable() {
        return isRemote()
                && !CommonUtils.isBlank(sandboxProperties.endpoint())
                && !CommonUtils.isBlank(sandboxProperties.authToken());
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request) {
        return execute(request, ExecutionControl.NONE);
    }

    @Override
    public SandboxExecutionResult execute(SandboxExecutionRequest request, ExecutionControl control) {
        ExecutionControl effectiveControl = control != null ? control : ExecutionControl.NONE;
        return isRemote()
                ? remoteClient.execute(request, effectiveControl)
                : localClient.execute(request, effectiveControl);
    }
}
