package com.athena.eval.service;

import com.athena.eval.model.EvalModels.RedactionHit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 线上会话脱敏器：按固定优先级识别并替换 API Key/Token、邮箱、身份证号、手机号、银行卡号、IPv4 与显式标注姓名。
 */
public final class EvalPiiRedactor {

        private static final List<RedactionRule> RULES = List.of(
                        new RedactionRule(
                                        "api_key",
                                        "[REDACTED_TOKEN]",
                                        Pattern.compile(
                                                        "(?:sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|Bearer\\s+[A-Za-z0-9._-]{20,}|eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})"),
                                        false),
                        new RedactionRule(
                                        "email",
                                        "[REDACTED_EMAIL]",
                                        Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
                                        false),
                        new RedactionRule(
                                        "cn_id_card",
                                        "[REDACTED_ID_CARD]",
                                        Pattern.compile(
                                                        "(?<!\\d)[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?!\\d)"),
                                        false),
                        new RedactionRule(
                                        "cn_phone",
                                        "[REDACTED_PHONE]",
                                        Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)"),
                                        false),
                        new RedactionRule(
                                        "bank_card",
                                        "[REDACTED_BANK_CARD]",
                                        Pattern.compile("(?<!\\d)(?:62|4|5)\\d{15,18}(?!\\d)"),
                                        false),
                        new RedactionRule(
                                        "ipv4",
                                        "[REDACTED_IP]",
                                        Pattern.compile(
                                                        "(?<!\\d)(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?!\\d)"),
                                        false),
                        new RedactionRule(
                                        "labeled_name",
                                        "[REDACTED_NAME]",
                                        Pattern.compile(
                                                        "((?:姓名|名字|联系人|收件人|我是|我叫)[:：\\s]*)([\\u4e00-\\u9fa5]{2,4})"),
                                        true));

        private EvalPiiRedactor() {
        }

        public record RedactionResult(String redactedText, List<RedactionHit> hits) {
        }

        private record RedactionRule(
                        String type, String placeholder, Pattern pattern, boolean preserveGroup1) {
        }

        public static RedactionResult redact(String input) {
                if (input == null || input.isEmpty()) {
                        return new RedactionResult(input == null ? "" : "", List.of());
                }
                String current = input;
                List<RedactionHit> hits = new ArrayList<>();
                for (RedactionRule rule : RULES) {
                        Matcher matcher = rule.pattern().matcher(current);
                        StringBuilder sb = new StringBuilder();
                        int count = 0;
                        while (matcher.find()) {
                                count++;
                                String replacement = rule.preserveGroup1()
                                                ? Matcher.quoteReplacement(matcher.group(1) + rule.placeholder())
                                                : Matcher.quoteReplacement(rule.placeholder());
                                matcher.appendReplacement(sb, replacement);
                        }
                        if (count > 0) {
                                matcher.appendTail(sb);
                                current = sb.toString();
                                hits.add(new RedactionHit(rule.type(), rule.placeholder(), count));
                        }
                }
                return new RedactionResult(current, List.copyOf(hits));
        }

        public static Object redactObject(Object value, List<RedactionHit> collectedHits) {
                if (value == null) {
                        return null;
                }
                if (value instanceof String str) {
                        RedactionResult res = redact(str);
                        if (collectedHits != null && !res.hits().isEmpty()) {
                                collectedHits.addAll(res.hits());
                        }
                        return res.redactedText();
                }
                if (value instanceof Map<?, ?> map) {
                        Map<String, Object> out = new LinkedHashMap<>(map.size());
                        for (Map.Entry<?, ?> entry : map.entrySet()) {
                                String key = String.valueOf(entry.getKey());
                                out.put(key, redactObject(entry.getValue(), collectedHits));
                        }
                        return out;
                }
                if (value instanceof List<?> list) {
                        List<Object> out = new ArrayList<>(list.size());
                        for (Object item : list) {
                                out.add(redactObject(item, collectedHits));
                        }
                        return out;
                }
                return value;
        }

        @SafeVarargs
        public static List<RedactionHit> mergeHits(List<RedactionHit>... hitLists) {
                Map<String, RedactionHit> merged = new LinkedHashMap<>();
                if (hitLists == null) {
                        return List.of();
                }
                for (List<RedactionHit> list : hitLists) {
                        if (list == null) {
                                continue;
                        }
                        for (RedactionHit hit : list) {
                                if (hit == null || hit.count() <= 0) {
                                        continue;
                                }
                                String key = hit.type() + "|" + hit.placeholder();
                                merged.compute(
                                                key,
                                                (k, existing) -> existing == null
                                                                ? new RedactionHit(
                                                                                hit.type(), hit.placeholder(),
                                                                                hit.count())
                                                                : new RedactionHit(
                                                                                hit.type(),
                                                                                hit.placeholder(),
                                                                                existing.count() + hit.count()));
                        }
                }
                return List.copyOf(merged.values());
        }
}
