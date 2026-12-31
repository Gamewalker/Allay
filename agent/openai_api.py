"""A chat client for any OpenAI-compatible API (POST <base>/chat/completions): OpenAI, OpenRouter, Groq, Mistral, a local server...

Same interface as ollama.Ollama, so the loop does not know which one it has. The loop's messages are in Ollama's format; the differences (tool
calls need ids, and their arguments are a JSON string) are handled here.
"""
from __future__ import annotations

import json
import time

import httpx


class OpenAICompatible:
    def __init__(self, url: str, key: str, model: str, timeout: float = 300.0, max_tokens: int = 2000) -> None:
        self.model = model
        self._options = {"temperature": 0, "max_tokens": max_tokens}
        self._client = httpx.Client(base_url=url, timeout=timeout, headers={"Authorization": f"Bearer {key}"} if key else {})

    def chat(self, messages: list[dict], tools: list[dict] | None = None) -> dict:
        """Returns {"message": {...}, "prompt_tokens", "eval_tokens", "prompt_ms", "eval_ms"}; the API reports no split, so eval_ms is the whole call."""
        started = time.monotonic()
        body = {"model": self.model, "messages": to_openai(messages)}
        if tools:
            body["tools"] = tools
        r = self._client.post("/chat/completions", json={**body, **self._options})
        while r.status_code == 400 and self._drop_refused_option(r.text):
            r = self._client.post("/chat/completions", json={**body, **self._options})
        if r.status_code != 200:
            raise ConnectionError(f"{self._client.base_url} answered HTTP {r.status_code} for the model '{self.model}': {r.text[:500]}")
        d = r.json()
        choice = d["choices"][0]
        message = choice["message"]
        if choice.get("finish_reason") == "length" and not message.get("content") and not message.get("tool_calls"):
            raise RuntimeError("the model used all its tokens before it answered (a reasoning model?): raise ALLAY_MAX_TOKENS")
        usage = d.get("usage") or {}
        return {"message": message, "prompt_tokens": usage.get("prompt_tokens", 0), "eval_tokens": usage.get("completion_tokens", 0),
                "prompt_ms": 0, "eval_ms": int((time.monotonic() - started) * 1000)}

    def _drop_refused_option(self, error: str) -> bool:
        """OpenAI's reasoning models refuse max_tokens (they want max_completion_tokens) and a temperature; other providers know only
        max_tokens. Adjust to what the error names, for this and later calls. False when there is nothing left to adjust."""
        if "max_tokens" in self._options and "max_tokens" in error:
            self._options["max_completion_tokens"] = self._options.pop("max_tokens")
            return True
        if "temperature" in self._options and "temperature" in error:
            del self._options["temperature"]
            return True
        return False

    def close(self) -> None:
        self._client.close()


def to_openai(messages: list[dict]) -> list[dict]:
    """The loop's messages in OpenAI's format. A tool result follows its call in order, so it takes the next open call's id."""
    out: list[dict] = []
    open_ids: list[str] = []
    made = 0
    for m in messages:
        if m.get("tool_calls"):
            calls = []
            for call in m["tool_calls"]:
                made += 1
                fn, args = call["function"], call["function"].get("arguments") or {}
                calls.append({**call, "id": call.get("id") or f"call{made:05d}", "type": "function",      # nine letters and digits: what Mistral accepts
                              "function": {**fn, "arguments": args if isinstance(args, str) else json.dumps(args)}})
            open_ids = [c["id"] for c in calls]
            m = {**m, "tool_calls": calls}
        elif m["role"] == "tool":
            m = {"role": "tool", "tool_call_id": open_ids.pop(0), "content": m["content"]}
        out.append(m)
    return out
