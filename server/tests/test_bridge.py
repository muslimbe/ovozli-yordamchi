import asyncio
import contextlib
import json
import socket
import sys
from pathlib import Path

import httpx
import pytest
import uvicorn
import websockets

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from bridge import Bridge, Settings, classify_failure, parse_tools  # noqa: E402

TOKEN = "test-token-0123456789"
FAKE_CLAUDE = (sys.executable, str(Path(__file__).with_name("fake_claude.py")))
TOOLS = [
    {"name": "find_contact", "description": "Find a contact", "params": {"name": "Contact name"}},
    {"name": "confirm_sms", "description": "Send the draft", "params": {}},
]


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@contextlib.asynccontextmanager
async def running_bridge(tmp_path, **overrides):
    overrides.setdefault("claude_cmd", FAKE_CLAUDE)
    settings = Settings(token=TOKEN, host="127.0.0.1", port=free_port(), runtime_dir=tmp_path / "runtime", **overrides)
    server = uvicorn.Server(uvicorn.Config(Bridge(settings).app, host=settings.host, port=settings.port, log_level="warning"))
    task = asyncio.create_task(server.serve())
    while not server.started:
        await asyncio.sleep(0.02)
    try:
        yield settings
    finally:
        server.should_exit = True
        await task


class FakePhone:
    """A phone that answers every tool call with `tool_answer`."""

    def __init__(self, ws, tool_answer=("ref=c1 name=\"Ali aka\" match=exact", False)):
        self.ws = ws
        self.tool_answer = tool_answer
        self.tool_calls = []

    async def send(self, **message):
        await self.ws.send(json.dumps(message))

    async def say(self, text):
        """Sends one utterance and returns the reply or error frame, serving tool calls meanwhile."""
        await self.send(type="user", text=text)
        while True:
            frame = json.loads(await asyncio.wait_for(self.ws.recv(), 20))
            if frame["type"] == "tool_call":
                self.tool_calls.append((frame["name"], frame["input"]))
                text_, is_error = self.tool_answer
                await self.send(type="tool_result", id=frame["id"], text=text_, is_error=is_error)
            else:
                return frame


@contextlib.asynccontextmanager
async def connected_phone(settings, **kwargs):
    url = f"ws://127.0.0.1:{settings.port}/phone"
    async with websockets.connect(url, additional_headers={"Authorization": f"Bearer {TOKEN}"}) as ws:
        phone = FakePhone(ws, **kwargs)
        await phone.send(type="hello", tools=TOOLS)
        await phone.send(type="session_start")
        yield phone


async def test_phone_without_the_token_is_rejected(tmp_path):
    async with running_bridge(tmp_path) as settings:
        url = f"ws://127.0.0.1:{settings.port}/phone"
        for headers in ({}, {"Authorization": "Bearer wrong"}):
            with pytest.raises(websockets.exceptions.InvalidStatus):
                async with websockets.connect(url, additional_headers=headers):
                    pass


async def test_mcp_endpoint_needs_its_own_secret(tmp_path):
    async with running_bridge(tmp_path) as settings:
        async with httpx.AsyncClient() as client:
            for headers in ({}, {"Authorization": f"Bearer {TOKEN}"}):
                response = await client.post(f"http://127.0.0.1:{settings.port}/mcp", json={}, headers=headers)
                assert response.status_code == 401


async def test_a_turn_returns_claudes_reply(tmp_path):
    async with running_bridge(tmp_path) as settings, connected_phone(settings) as phone:
        assert await phone.say("salom") == {"type": "reply", "text": "echo: salom"}
        assert await phone.say("yana") == {"type": "reply", "text": "echo: yana"}


async def test_claude_sees_the_tools_the_phone_announced(tmp_path):
    async with running_bridge(tmp_path) as settings, connected_phone(settings) as phone:
        assert (await phone.say("tools"))["text"] == "find_contact,confirm_sms"


async def test_tool_call_is_relayed_to_the_phone_and_back(tmp_path):
    async with running_bridge(tmp_path) as settings, connected_phone(settings) as phone:
        reply = await phone.say('tool find_contact {"name": "Ali"}')
        assert phone.tool_calls == [("find_contact", {"name": "Ali"})]
        assert reply == {"type": "reply", "text": 'ok: ref=c1 name="Ali aka" match=exact'}


async def test_tool_error_from_the_phone_reaches_claude_as_an_error(tmp_path):
    answer = ("Not sent: the user has not answered yet.", True)
    async with running_bridge(tmp_path) as settings, connected_phone(settings, tool_answer=answer) as phone:
        reply = await phone.say("tool confirm_sms {}")
        assert reply["text"].startswith("error:") and "has not answered" in reply["text"]


async def test_api_key_never_reaches_claude(tmp_path, monkeypatch):
    monkeypatch.setenv("ANTHROPIC_API_KEY", "sk-ant-should-not-be-used")
    monkeypatch.setenv("ANTHROPIC_AUTH_TOKEN", "should-not-be-used")
    async with running_bridge(tmp_path) as settings, connected_phone(settings) as phone:
        assert (await phone.say("env"))["text"] == "key=absent"


async def test_subscription_limit_is_reported_and_the_next_turn_recovers(tmp_path):
    async with running_bridge(tmp_path) as settings, connected_phone(settings) as phone:
        failed = await phone.say("limit")
        assert failed["type"] == "error" and failed["code"] == "limit"
        assert await phone.say("salom") == {"type": "reply", "text": "echo: salom"}


async def test_silent_claude_times_out(tmp_path):
    async with running_bridge(tmp_path, idle_timeout=1.0) as settings, connected_phone(settings) as phone:
        failed = await phone.say("stall")
        assert failed["type"] == "error" and failed["code"] == "timeout"


async def test_missing_claude_binary_is_reported(tmp_path):
    missing = ("claude-binary-that-does-not-exist",)
    async with running_bridge(tmp_path, claude_cmd=missing) as settings, connected_phone(settings) as phone:
        failed = await phone.say("salom")
        assert failed["type"] == "error" and failed["code"] == "internal"


def test_parse_tools_rejects_malformed_tools():
    assert parse_tools(TOOLS) == TOOLS
    with pytest.raises(ValueError):
        parse_tools([{"name": "bad name", "description": "x"}])
    with pytest.raises(ValueError):
        parse_tools([{"name": "ok", "description": "x", "params": {"a": 1}}])


def test_failures_are_classified():
    assert classify_failure("Claude usage limit reached").code == "limit"
    assert classify_failure("Invalid API key · Please run /login").code == "auth"
    assert classify_failure("something else").code == "internal"
