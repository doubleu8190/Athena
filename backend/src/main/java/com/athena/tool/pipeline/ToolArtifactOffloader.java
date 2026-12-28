package com.athena.tool.pipeline;

import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeContext;
import java.nio.charset.StandardCharsets;
import org.springframework.lang.Nullable;

/**
 * 工具输出产物卸载器，将超过字节阈值的成功输出持久化为图产物并替换为摘要引用。
 */
public final class ToolArtifactOffloader {

    private static final int MIN_OFFLOAD_THRESHOLD_BYTES = 128;
    private static final String MIME_TEXT_PLAIN = "text/plain";
    private static final String ARTIFACT_TAG_PREFIX = "[artifact:";
    private static final String ARTIFACT_TAG_SUFFIX = "] ";

    private final @Nullable GraphArtifactStore fallbackArtifactStore;
    private final int offloadThresholdBytes;

    /**
     * 构造产物卸载器实例。
     *
     * @param artifactStore         节点上下文未携带产物存储时的兜底存储；可为 {@code null}
     * @param offloadThresholdBytes 触发卸载的 UTF-8 字节阈值（最小值被钳制为 128）
     */
    public ToolArtifactOffloader(@Nullable GraphArtifactStore artifactStore, int offloadThresholdBytes) {
        this.fallbackArtifactStore = artifactStore;
        this.offloadThresholdBytes = Math.max(MIN_OFFLOAD_THRESHOLD_BYTES, offloadThresholdBytes);
    }

    /**
     * 返回触发产物卸载的 UTF-8 字节阈值。
     *
     * @return 生效的卸载阈值（字节）
     */
    public int offloadThresholdBytes() {
        return offloadThresholdBytes;
    }

    /**
     * 在输出超过阈值且产物存储可用时，将完整文本卸载为产物引用。
     *
     * @param invocation 工具调用上下文
     * @param result     工具执行结果
     * @return 卸载后的结果对象；未满足卸载条件时原样返回
     */
    public ToolInvocationResult maybeOffload(ToolInvocation invocation, ToolInvocationResult result) {
        NodeContext ctx = invocation.nodeContext();
        GraphArtifactStore store = ctx != null && ctx.artifactStore() != null
                ? ctx.artifactStore()
                : fallbackArtifactStore;
        if (!canOffload(result, ctx, store)) {
            return result;
        }
        int byteSize = result.outputText().getBytes(StandardCharsets.UTF_8).length;
        if (byteSize <= offloadThresholdBytes) {
            return result;
        }
        ArtifactRef ref = store.storeText(
                ctx.threadId(),
                result.outputText(),
                MIME_TEXT_PLAIN,
                GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        String condensed = ARTIFACT_TAG_PREFIX + ref.artifactId() + ARTIFACT_TAG_SUFFIX + ref.summary();
        return result.withArtifact(ref, condensed);
    }

    private static boolean canOffload(
            ToolInvocationResult result, @Nullable NodeContext ctx, @Nullable GraphArtifactStore store) {
        return result.success() && store != null && ctx != null && result.outputText() != null;
    }
}
