package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.service.EvalPiiRedactor.RedactionResult;
import org.junit.jupiter.api.Test;

class EvalPiiRedactorTest {

    @Test
    void redactsCommonPiiTypesAndTokens() {
        String raw =
                "我是张三，手机号 13812345678，邮箱 alice.wang@example.com，"
                        + "身份证 11010119900101123X，银行卡 6222021234567890123，"
                        + "服务器 192.168.10.25，Key: sk-proj1234567890abcdefg。";

        RedactionResult res = EvalPiiRedactor.redact(raw);
        String out = res.redactedText();

        assertFalse(out.contains("张三"));
        assertFalse(out.contains("13812345678"));
        assertFalse(out.contains("alice.wang@example.com"));
        assertFalse(out.contains("11010119900101123X"));
        assertFalse(out.contains("6222021234567890123"));
        assertFalse(out.contains("192.168.10.25"));
        assertFalse(out.contains("sk-proj1234567890abcdefg"));

        assertTrue(out.contains("我是[REDACTED_NAME]"));
        assertTrue(out.contains("[REDACTED_PHONE]"));
        assertTrue(out.contains("[REDACTED_EMAIL]"));
        assertTrue(out.contains("[REDACTED_ID_CARD]"));
        assertTrue(out.contains("[REDACTED_BANK_CARD]"));
        assertTrue(out.contains("[REDACTED_IP]"));
        assertTrue(out.contains("[REDACTED_TOKEN]"));
        assertEquals(7, res.hits().size());
    }

    @Test
    void preservesNormalTextWithoutFalsePositives() {
        String raw = "订单 ORD-9021 超过 15 天还能退货吗？金额 128.50 元。";
        RedactionResult res = EvalPiiRedactor.redact(raw);
        assertEquals(raw, res.redactedText());
        assertTrue(res.hits().isEmpty());
    }
}
