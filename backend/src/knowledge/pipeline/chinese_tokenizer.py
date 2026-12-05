"""基于 Jieba 的中文分词器（对应 ChineseTokenizer.java）。"""

from __future__ import annotations

import re
from collections.abc import Sequence

import jieba

MAX_KEYWORD_TOKENS = 20

_IDENTIFIER_PATTERN = re.compile(r"[A-Za-z][A-Za-z0-9_.:/+-]*|\d+(?:\.\d+)+")
_PRIORITY_IDENTIFIER_PATTERN = re.compile(
    r"^(?:(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9_.:/@+-]+|\d+(?:[._:/-]\d+)+)$"
)
_TSQUERY_SANITIZE_PATTERN = re.compile(r"[&|!():*'\\]+")
_CJK_RUN_PATTERN = re.compile(r"[\u4e00-\u9fff]+")

# 过滤高频中英文结构停用词（严格保留否定词与单字母等级）
_KEYWORD_STOPWORDS = frozenset(
    {
        "的",
        "了",
        "在",
        "是",
        "和",
        "与",
        "及",
        "或",
        "也",
        "都",
        "就",
        "中",
        "里",
        "着",
        "过",
        "把",
        "被",
        "对",
        "从",
        "到",
        "为",
        "之",
        "其",
        "这",
        "那",
        "什么",
        "怎么",
        "怎样",
        "如何",
        "多少",
        "是否",
        "分别",
        "还是",
        "请问",
        "哪些",
        "哪个",
        "哪里",
        "为什么",
        "一下",
        "吗",
        "呢",
        "啊",
        "吧",
        "呀",
        "the",
        "a",
        "an",
        "is",
        "are",
        "was",
        "were",
        "be",
        "been",
        "being",
        "of",
        "to",
        "in",
        "for",
        "on",
        "with",
        "at",
        "by",
        "from",
        "as",
        "and",
        "or",
        "if",
        "that",
        "this",
        "these",
        "those",
        "it",
        "its",
        "what",
        "which",
        "who",
        "whom",
        "where",
        "when",
        "why",
        "how",
        "do",
        "does",
        "did",
        "can",
        "could",
        "should",
        "would",
        "will",
        "please",
        "about",
        "into",
    }
)


class ChineseTokenizer:
    """对中文检索查询与切片文本执行确定性分词（兼顾中英混合、版本号与二元切词召回）。"""

    def tokenize(self, text: str) -> list[str]:
        if not text or not text.strip():
            return []

        tokens: dict[str, None] = {}
        # 1. Jieba 搜索模式分词（细粒度切分长词并保留复合词）
        for raw in jieba.cut_for_search(text):
            normalized = raw.strip().lower()
            if normalized:
                tokens.setdefault(normalized, None)

        # 2. 提取英文标识符、混合编号与多段版本号（如 v2.1.0、HTTP_500、1.2.3）
        for match in _IDENTIFIER_PATTERN.finditer(text):
            ident = match.group(0).lower()
            if ident:
                tokens.setdefault(ident, None)

        # 3. 对连续中文片段补充二元切词（Bigram），提升未登录词与局部子串在 tsvector 中的召回率
        for cjk_match in _CJK_RUN_PATTERN.finditer(text):
            run = cjk_match.group(0)
            if len(run) >= 2:
                for i in range(len(run) - 1):
                    tokens.setdefault(run[i : i + 2], None)

        return list(tokens.keys())

    def build_search_document_text(self, text: str) -> str:
        """将分词结果拼接为空格分隔文本，供 PostgreSQL to_tsvector('simple', ...) 入库。"""
        return " ".join(self.tokenize(text))

    def build_ts_query(self, tokens: Sequence[str]) -> str:
        """从检索词中筛选高区分度词元并构造安全的 PostgreSQL OR tsquery 表达式。"""
        if not tokens:
            return ""

        filtered: list[str] = []
        for token in tokens:
            if not token:
                continue
            trimmed = token.strip().lower()
            if not trimmed or trimmed in _KEYWORD_STOPWORDS:
                continue
            safe = _TSQUERY_SANITIZE_PATTERN.sub(" ", trimmed).strip()
            if not safe:
                continue
            for part in safe.split():
                if part and part not in _KEYWORD_STOPWORDS:
                    filtered.append(part)

        if not filtered:
            return ""

        priority: list[str] = []
        regular: list[str] = []
        seen: set[str] = set()
        for tok in filtered:
            if tok in seen:
                continue
            seen.add(tok)
            if _PRIORITY_IDENTIFIER_PATTERN.match(tok):
                priority.append(tok)
            else:
                regular.append(tok)

        selected = (priority + regular)[:MAX_KEYWORD_TOKENS]
        quoted = ["'" + s.replace("'", "''") + "'" for s in selected]
        return " | ".join(quoted)
