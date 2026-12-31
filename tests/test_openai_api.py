"""The OpenAI-compatible chat client, against a stand-in API that is as strict as the real ones."""
import json
from dataclasses import replace

import httpx
import pytest

from agent.config import Settings
from agent.loop import Agent, make_llm
from agent.ollama import Ollama
from agent.openai_api import OpenAICompatible, to_openai


def client(handler, **kw) -> OpenAICompatible:
    llm = OpenAICompatible("https://api.example/v1", "sk-test", "m", **kw)
    llm._client = httpx.Client(base_url="https://api.example/v1", headers=llm._client.headers, transport=httpx.MockTransport(handler))
    return llm


def reply(message: dict, finish="stop") -> httpx.Response:
    return httpx.Response(200, json={"choices": [{"message": message, "finish_reason": finish}], "usage": {"prompt_tokens": 9, "completion_tokens": 3}})


def test_a_question_goes_through_a_tool_call_to_an_answer(graph):
    bodies = []

    def handler(req):
        assert str(req.url) == "https://api.example/v1/chat/completions" and req.headers["authorization"] == "Bearer sk-test"
        bodies.append(json.loads(req.content))
        if len(bodies) == 1:
            return reply({"role": "assistant", "content": None, "reasoning_content": "hm", "tool_calls": [
                {"id": "abc", "type": "function", "function": {"name": "get_recipes", "arguments": '{"name": "furnace"}'}}]}, "tool_calls")
        return reply({"role": "assistant", "content": "Eight cobblestone."})
    r = Agent(replace(Settings(), trace=None), graph, client(handler)).run("how do I make a furnace?")
    assert (r.status, r.answer, [s.tool for s in r.steps], r.usage["prompt_tokens"]) == ("ok", "Eight cobblestone.", ["get_recipes"], 18)
    call, result = bodies[1]["messages"][-2:]
    assert call["tool_calls"][0]["id"] == result["tool_call_id"] == "abc" and call["reasoning_content"] == "hm" and result.keys() == {"role", "tool_call_id", "content"}
    assert json.loads(call["tool_calls"][0]["function"]["arguments"]) == {"name": "furnace"}


def test_calls_without_an_id_get_one_and_results_are_matched_in_order():
    calls = [{"function": {"name": "find", "arguments": {"query": q}}} for q in ("a", "b")]       # as the loop's own wiki lookup writes them
    call, first, second = to_openai([{"role": "assistant", "content": "", "tool_calls": calls},
                                     {"role": "tool", "tool_name": "find", "content": "A"}, {"role": "tool", "tool_name": "find", "content": "B"}])
    ids = [c["id"] for c in call["tool_calls"]]
    assert len(set(ids)) == 2 and [first["tool_call_id"], second["tool_call_id"]] == ids and all(len(i) == 9 and i.isalnum() for i in ids)
    assert call["tool_calls"][0]["function"]["arguments"] == '{"query": "a"}'


def test_options_a_model_refuses_are_adjusted_once_and_remembered():
    bodies = []

    def handler(req):
        body = json.loads(req.content)
        bodies.append(body)
        if "max_tokens" in body:
            return httpx.Response(400, json={"error": {"message": "Unsupported parameter: 'max_tokens'. Use 'max_completion_tokens' instead."}})
        if "temperature" in body:
            return httpx.Response(400, json={"error": {"message": "Unsupported value: 'temperature' does not support 0."}})
        return reply({"role": "assistant", "content": "ok"})
    llm = client(handler, max_tokens=77)
    llm.chat([{"role": "user", "content": "q"}])
    llm.chat([{"role": "user", "content": "q"}])
    assert len(bodies) == 4 and bodies[-1]["max_completion_tokens"] == 77


def test_errors_say_what_the_provider_said_and_never_the_key():
    with pytest.raises(ConnectionError, match="HTTP 401.*bad key") as exc:
        client(lambda r: httpx.Response(401, text="bad key")).chat([{"role": "user", "content": "q"}])
    assert "sk-test" not in str(exc.value)
    with pytest.raises(RuntimeError, match="ALLAY_MAX_TOKENS"):
        client(lambda r: reply({"role": "assistant", "content": ""}, "length")).chat([{"role": "user", "content": "q"}])


def test_the_url_in_the_environment_chooses_the_client(monkeypatch):
    assert isinstance(make_llm(Settings.from_env()), Ollama) and Settings.from_env().max_tokens == 350
    monkeypatch.setenv("ALLAY_OPENAI_URL", "https://api.example/v1/")
    monkeypatch.setenv("ALLAY_OPENAI_KEY", "sk-test")
    s = Settings.from_env()
    assert isinstance(make_llm(s), OpenAICompatible) and s.openai_url == "https://api.example/v1" and s.max_tokens == 2000
    assert "sk-test" not in repr(s)
