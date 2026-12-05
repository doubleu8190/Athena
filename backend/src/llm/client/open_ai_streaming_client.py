"""OpenAI 兼容流式 Chat Completions 客户端（对应 OpenAiStreamingClient.java）。"""

from __future__ import annotations

import json
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import Any

import httpx2
from config.http_client_config import HttpClientConfig
from openai import AsyncOpenAI


class RunCancelledError(RuntimeError):
    """流式生成期间检测到 Run 已被取消时抛出的受控取消异常。"""


@dataclass(frozen=True, slots=True)
class ToolCallChunkResult:
    call_id: str
    name: str
    arguments_json: str


@dataclass(frozen=True, slots=True)
class StreamResult:
    content: str
    reasoning_content: str
    tool_calls: tuple[ToolCallChunkResult, ...] = ()
    finish_reason: str | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    total_tokens: int | None = None


@dataclass(frozen=True, slots=True)
class ChatCompletionRequest:
    base_url: str
    api_key: str
    model: str
    messages: list[dict[str, Any]]
    tools: list[dict[str, Any]] = field(default_factory=list)
    max_tokens: int = 4096
    temperature: float | None = None
    timeout_seconds: float = 120.0


class OpenAiStreamingClient:
    """支持正文增量、reasoning_content/reasoning 思考增量与工具调用分片重组的流式客户端。"""

    def __init__(self, *, transport: httpx2.AsyncBaseTransport | None = None) -> None:
        self._transport = transport

    def _build_client(self, request: ChatCompletionRequest) -> AsyncOpenAI:
        http_client = HttpClientConfig.create_async_client(
            timeout_seconds=request.timeout_seconds,
            transport=self._transport,
        )
        return AsyncOpenAI(
            api_key=request.api_key,
            base_url=request.base_url.rstrip("/"),
            max_retries=0,
            http_client=http_client,
        )

    async def complete_chat(self, request: ChatCompletionRequest) -> StreamResult:
        """发起非流式 Chat Completions 请求（供自动标题生成与上下文压缩复用）。"""
        client = self._build_client(request)
        params: dict[str, Any] = {
            "model": request.model,
            "messages": request.messages,
            "max_tokens": request.max_tokens,
            "stream": False,
        }
        if request.temperature is not None:
            params["temperature"] = request.temperature
        if request.tools:
            params["tools"] = request.tools
            params["tool_choice"] = "auto"

        try:
            response = await client.chat.completions.create(**params)
        finally:
            await client.close()

        usage = getattr(response, "usage", None)
        input_tokens = getattr(usage, "prompt_tokens", None) if usage is not None else None
        output_tokens = getattr(usage, "completion_tokens", None) if usage is not None else None
        total_tokens = getattr(usage, "total_tokens", None) if usage is not None else None

        choices = getattr(response, "choices", None) or ()
        if not choices:
            return StreamResult(
                content="",
                reasoning_content="",
                tool_calls=(),
                finish_reason=None,
                input_tokens=input_tokens,
                output_tokens=output_tokens,
                total_tokens=total_tokens,
            )
        choice = choices[0]
        finish_reason = getattr(choice, "finish_reason", None)
        message = getattr(choice, "message", None)
        raw_content = getattr(message, "content", None) if message is not None else None
        content = raw_content if isinstance(raw_content, str) else ""
        reasoning = self._extract_reasoning(message) or ""

        parsed_tool_calls: list[ToolCallChunkResult] = []
        for idx, tc in enumerate(getattr(message, "tool_calls", None) or ()):
            call_id = str(getattr(tc, "id", None) or "").strip() or f"call_{idx}"
            fn = getattr(tc, "function", None)
            name = str(getattr(fn, "name", None) or "")
            raw_args = getattr(fn, "arguments", None)
            arguments_json = str(raw_args) if raw_args else json.dumps({})
            parsed_tool_calls.append(
                ToolCallChunkResult(call_id=call_id, name=name, arguments_json=arguments_json)
            )

        return StreamResult(
            content=content,
            reasoning_content=reasoning,
            tool_calls=tuple(parsed_tool_calls),
            finish_reason=finish_reason,
            input_tokens=input_tokens,
            output_tokens=output_tokens,
            total_tokens=total_tokens,
        )

    async def stream_chat(
        self,
        request: ChatCompletionRequest,
        *,
        on_text_delta: Callable[[str], Awaitable[None]] | None = None,
        on_reasoning_delta: Callable[[str], Awaitable[None]] | None = None,
        should_cancel: Callable[[], Awaitable[bool]] | None = None,
    ) -> StreamResult:
        # 发起请求前先检查是否已处于取消态，避免无效外部 LLM 调用
        if should_cancel is not None and await should_cancel():
            raise RunCancelledError("LLM stream cancelled")

        client = self._build_client(request)
        params: dict[str, Any] = {
            "model": request.model,
            "messages": request.messages,
            "max_tokens": request.max_tokens,
            "stream": True,
            "stream_options": {"include_usage": True},
        }
        if request.temperature is not None:
            params["temperature"] = request.temperature
        if request.tools:
            params["tools"] = request.tools
            params["tool_choice"] = "auto"

        content_parts: list[str] = []
        reasoning_parts: list[str] = []
        tool_acc: dict[int, dict[str, str]] = {}
        finish_reason: str | None = None
        input_tokens: int | None = None
        output_tokens: int | None = None
        total_tokens: int | None = None

        stream: Any = None
        try:
            stream = await client.chat.completions.create(**params)
            async for chunk in stream:
                # 流式消费期间检测到取消信号时，立即关闭底层流并抛出受控取消异常
                if should_cancel is not None and await should_cancel():
                    close_fn = getattr(stream, "close", None)
                    if callable(close_fn):
                        await close_fn()
                    raise RunCancelledError("LLM stream cancelled")
                usage = getattr(chunk, "usage", None)
                if usage is not None:
                    input_tokens = getattr(usage, "prompt_tokens", input_tokens)
                    output_tokens = getattr(usage, "completion_tokens", output_tokens)
                    total_tokens = getattr(usage, "total_tokens", total_tokens)
                choices = getattr(chunk, "choices", None) or ()
                if not choices:
                    continue
                choice = choices[0]
                if getattr(choice, "finish_reason", None):
                    finish_reason = choice.finish_reason
                delta = choice.delta
                reasoning = self._extract_reasoning(delta)
                if reasoning:
                    reasoning_parts.append(reasoning)
                    if on_reasoning_delta is not None:
                        await on_reasoning_delta(reasoning)
                text = getattr(delta, "content", None)
                if isinstance(text, str) and text:
                    content_parts.append(text)
                    if on_text_delta is not None:
                        await on_text_delta(text)
                for tc in getattr(delta, "tool_calls", None) or ():
                    idx = int(getattr(tc, "index", 0))
                    state = tool_acc.setdefault(idx, {"id": "", "name": "", "arguments": ""})
                    if getattr(tc, "id", None):
                        state["id"] = str(tc.id)
                    fn = getattr(tc, "function", None)
                    if fn is not None:
                        if getattr(fn, "name", None):
                            state["name"] = str(fn.name)
                        if getattr(fn, "arguments", None):
                            state["arguments"] += str(fn.arguments)
        finally:
            await client.close()

        tool_calls = tuple(
            ToolCallChunkResult(
                call_id=tool_acc[i]["id"] or f"call_{i}",
                name=tool_acc[i]["name"],
                arguments_json=tool_acc[i]["arguments"] or json.dumps({}),
            )
            for i in sorted(tool_acc)
        )
        return StreamResult(
            content="".join(content_parts),
            reasoning_content="".join(reasoning_parts),
            tool_calls=tool_calls,
            finish_reason=finish_reason,
            input_tokens=input_tokens,
            output_tokens=output_tokens,
            total_tokens=total_tokens,
        )

    @staticmethod
    def _extract_reasoning(delta: Any) -> str | None:
        for attr in ("reasoning_content", "reasoning"):
            val = getattr(delta, attr, None)
            if isinstance(val, str) and val:
                return val
        extra = getattr(delta, "model_extra", None)
        if isinstance(extra, dict):
            for attr in ("reasoning_content", "reasoning"):
                val = extra.get(attr)
                if isinstance(val, str) and val:
                    return val
        return None
