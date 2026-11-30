package com.athena.llm.client;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.stereotype.Component;

/**
 * 基于 jtokkit 的精确 Token 计数器（支持 cl100k_base 与 o200k_base，未知编码回退 o200k_base）。
 */
@Component
public class TokenCounter {

    private final EncodingRegistry registry;
    private final Encoding cl100kEncoding;
    private final Encoding o200kEncoding;

    public TokenCounter() {
        this.registry = Encodings.newDefaultEncodingRegistry();
        this.cl100kEncoding = registry.getEncoding(EncodingType.CL100K_BASE);
        this.o200kEncoding = registry.getEncoding(EncodingType.O200K_BASE);
    }

    /**
     * 使用指定编码（cl100k_base / o200k_base）计算文本 Token 数；空串返回 0。
     */
    public int countTokens(String text, String tokenizerEncoding) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        Encoding encoding = resolveEncoding(tokenizerEncoding);
        return encoding.countTokensOrdinary(text);
    }

    /**
     * 使用默认 o200k_base 编码估算文本 Token 数。
     */
    public int countTokens(String text) {
        return countTokens(text, "o200k_base");
    }

    /**
     * 按模型消息结构估算单条对话消息 Token 开销（含固定角色/分隔符余量）。
     */
    public int countMessageTokens(String role, String content, String tokenizerEncoding) {
        int roleTokens = countTokens(role, tokenizerEncoding);
        int contentTokens = countTokens(content, tokenizerEncoding);
        return 4 + roleTokens + contentTokens;
    }

    private Encoding resolveEncoding(String tokenizerEncoding) {
        if ("cl100k_base".equalsIgnoreCase(tokenizerEncoding)) {
            return cl100kEncoding;
        }
        return o200kEncoding;
    }
}
