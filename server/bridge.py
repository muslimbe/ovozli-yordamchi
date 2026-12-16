"""Bridge between the phone app and Claude Code running on a Claude subscription.

    phone app  <-- WebSocket /phone -->  this server  <-- stdin/stdout -->  claude -p
                                              ^                                 |
                                              +------ MCP over HTTP /mcp -------+

The phone sends what the user said. The server passes it to a headless Claude Code process
that is logged in with the subscription (never an API key). Claude's only tools are the
phone's own tools, which this server exposes to it over MCP and relays to the phone.
"""

from __future__ import annotations

import asyncio
import contextlib
import hmac
import json
import logging
import os
import secrets
import shlex
import shutil
import sys
import uuid
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import mcp.types as types
import uvicorn
from mcp.server.lowlevel import Server
from mcp.server.streamable_http_manager import StreamableHTTPSessionManager
from starlette.applications import Starlette
from starlette.responses import PlainTextResponse
from starlette.routing import Route, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect

log = logging.getLogger("bridge")

HERE = Path(__file__).resolve().parent

# With one of these set, Claude Code bills an API key instead of using the subscription login.
API_KEY_ENV = ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")


@dataclass(frozen=True)
class Settings:
    token: str
    host: str = "0.0.0.0"
    port: int = 8787
    model: str = "haiku"
    effort: str = "low"
    claude_cmd: tuple[str, ...] = ("claude",)
    idle_timeout: float = 60.0
    tool_timeout: float = 30.0
    runtime_dir: Path = HERE / "runtime"

    @classmethod
    def from_env(cls) -> "Settings":
        token = os.environ.get("BRIDGE_TOKEN", "").strip()
        if len(token) < 16:
            raise SystemExit("BRIDGE_TOKEN is missing or shorter than 16 characters. Set it in server/.env.")
        return cls(
            token=token,
            host=os.environ.get("BRIDGE_HOST", cls.host),
            port=int(os.environ.get("BRIDGE_PORT", cls.port)),
            model=os.environ.get("BRIDGE_MODEL", cls.model),
            effort=os.environ.get("BRIDGE_EFFORT", cls.effort),
            claude_cmd=tuple(shlex.split(os.environ.get("BRIDGE_CLAUDE_CMD", "claude"), posix=os.name != "nt")),
            idle_timeout=float(os.environ.get("BRIDGE_IDLE_TIMEOUT", cls.idle_timeout)),
            tool_timeout=float(os.environ.get("BRIDGE_TOOL_TIMEOUT", cls.tool_timeout)),
        )


class ClaudeError(Exception):
    """A failed turn. `spoken` is short Uzbek text the phone reads to the user."""

    def __init__(self, code: str, spoken: str, detail: str = "") -> None:
        super().__init__(f"{code}: {detail or spoken}")
        self.code = code
        self.spoken = spoken


def resolve_claude(cmd: tuple[str, ...]) -> list[str]:
    """Finds the real executable. On Windows the npm shim is a .cmd file, which mangles
    multi-line arguments, so the claude.exe behind it is used instead."""
    found = shutil.which(cmd[0])
    if found is None:
        raise ClaudeError("internal", "Serverda Claude Code topilmadi.", f"{cmd[0]} is not on PATH")
    path = Path(found)
    if os.name == "nt" and path.suffix.lower() in (".cmd", ".bat", ".ps1"):
        exe = path.parent / "node_modules" / "@anthropic-ai" / "claude-code" / "bin" / "claude.exe"
        if exe.exists():
            path = exe
    return [str(path), *cmd[1:]]


class ClaudeSession:
    """One headless Claude Code process, kept alive for one voice conversation."""

    def __init__(self, settings: Settings, mcp_config: Path, system_prompt: str) -> None:
        self._settings = settings
        self._mcp_config = mcp_config
        self._system_prompt = system_prompt
        self._proc: asyncio.subprocess.Process | None = None
        self._stderr_tail: deque[str] = deque(maxlen=20)
        self._stderr_task: asyncio.Task[None] | None = None

    def argv(self) -> list[str]:
        s = self._settings
        return [
            *resolve_claude(s.claude_cmd),
            "--print",
            "--input-format", "stream-json",
            "--output-format", "stream-json",
            "--verbose",  # stream-json output requires it in print mode
            "--model", s.model,
            "--effort", s.effort,
            "--system-prompt", self._system_prompt,
            "--tools", "",  # no built-in tools: no shell, no files, no web
            "--mcp-config", str(self._mcp_config),
            "--strict-mcp-config",  # only the phone's tools, none of the host's own MCP servers
            "--allowedTools", "mcp__phone",
            "--permission-mode", "dontAsk",  # anything not allowed above is denied, never prompted
            "--setting-sources", "",  # ignore the host user's settings, plugins and hooks
            "--disable-slash-commands",
            "--no-session-persistence",
        ]

    async def start(self) -> None:
        env = {k: v for k, v in os.environ.items() if k not in API_KEY_ENV}
        self._settings.runtime_dir.mkdir(parents=True, exist_ok=True)
        self._proc = await asyncio.create_subprocess_exec(
            *self.argv(),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=self._settings.runtime_dir,  # an empty directory: no project files, no CLAUDE.md
            env=env,
            limit=4 * 1024 * 1024,
        )
        self._stderr_task = asyncio.create_task(self._drain_stderr())

    async def _drain_stderr(self) -> None:
        assert self._proc is not None and self._proc.stderr is not None
        async for raw in self._proc.stderr:
            line = raw.decode("utf-8", "replace").rstrip()
            if line:
                self._stderr_tail.append(line)
                log.debug("claude stderr: %s", line)

    async def turn(self, text: str) -> str:
        """Sends one user utterance and returns Claude's final reply."""
        proc = self._proc
        if proc is None or proc.stdin is None or proc.stdout is None or proc.returncode is not None:
            raise ClaudeError("internal", "Claude ishga tushmadi.", self._tail())
        message = {"type": "user", "message": {"role": "user", "content": [{"type": "text", "text": text}]}}
        try:
            proc.stdin.write((json.dumps(message, ensure_ascii=False) + "\n").encode("utf-8"))
            await proc.stdin.drain()
        except (BrokenPipeError, ConnectionResetError) as e:
            raise ClaudeError("internal", "Claude ishga tushmadi.", self._tail()) from e

        while True:
            try:
                # Claude Code can wait on a subscription limit without printing anything,
                # so silence is treated as a failure instead of being waited out.
                raw = await asyncio.wait_for(proc.stdout.readline(), self._settings.idle_timeout)
            except asyncio.TimeoutError as e:
                raise ClaudeError(
                    "timeout",
                    "Claude javob bermadi. Obuna limiti tugagan bo'lishi mumkin.",
                    f"no output for {self._settings.idle_timeout:.0f}s",
                ) from e
            if not raw:
                raise ClaudeError("internal", "Claude kutilmaganda to'xtadi.", self._tail())
            try:
                event = json.loads(raw)
            except ValueError:
                continue
            if isinstance(event, dict) and event.get("type") == "result":
                result = str(event.get("result") or "").strip()
                if event.get("is_error"):
                    raise classify_failure(result or str(event.get("subtype") or ""))
                return result

    def _tail(self) -> str:
        return " | ".join(self._stderr_tail) or "no stderr output"

    async def close(self) -> None:
        proc, self._proc = self._proc, None
        if proc is None:
            return
        if proc.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                proc.terminate()
            try:
                await asyncio.wait_for(proc.wait(), 3)
            except asyncio.TimeoutError:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
                await proc.wait()
        if self._stderr_task is not None:
            self._stderr_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._stderr_task


def classify_failure(text: str) -> ClaudeError:
    lowered = text.lower()
    if "limit" in lowered:
        return ClaudeError("limit", "Obuna limiti tugagan, keyinroq urinib ko'ring.", text)
    if "login" in lowered or "auth" in lowered or "api key" in lowered:
        return ClaudeError("auth", "Serverda Claude hisobiga kirilmagan.", text)
    return ClaudeError("internal", "Claude xato qaytardi.", text)


class Phone:
    """The connected phone: its tool list, its conversation, and tool calls waiting on it."""

    def __init__(self, ws: WebSocket, tool_timeout: float) -> None:
        self.ws = ws
        self.tools: list[dict[str, Any]] = []
        self.session: ClaudeSession | None = None
        self._tool_timeout = tool_timeout
        self._pending: dict[str, asyncio.Future[tuple[str, bool]]] = {}
        self._send_lock = asyncio.Lock()

    async def send(self, message: dict[str, Any]) -> None:
        async with self._send_lock:
            await self.ws.send_text(json.dumps(message, ensure_ascii=False))

    async def call_tool(self, name: str, arguments: dict[str, Any]) -> tuple[str, bool]:
        """Runs a tool on the phone. Returns (text, is_error)."""
        call_id = uuid.uuid4().hex
        future: asyncio.Future[tuple[str, bool]] = asyncio.get_running_loop().create_future()
        self._pending[call_id] = future
        try:
            await self.send({"type": "tool_call", "id": call_id, "name": name, "input": arguments})
            return await asyncio.wait_for(future, self._tool_timeout)
        except asyncio.TimeoutError:
            return "The phone did not answer in time.", True
        finally:
            self._pending.pop(call_id, None)

    def resolve(self, call_id: str, text: str, is_error: bool) -> None:
        future = self._pending.get(call_id)
        if future is not None and not future.done():
            future.set_result((text, is_error))

    def fail_pending(self) -> None:
        for future in self._pending.values():
            if not future.done():
                future.set_result(("The phone disconnected.", True))

    async def end_session(self) -> None:
        session, self.session = self.session, None
        if session is not None:
            await session.close()


def parse_tools(raw: Any) -> list[dict[str, Any]]:
    """Validates the tool list the phone announces: name, description, {param: description}."""
    tools = []
    for item in raw if isinstance(raw, list) else []:
        name, description, params = item.get("name"), item.get("description"), item.get("params", {})
        if not (isinstance(name, str) and name.isidentifier() and isinstance(description, str)):
            raise ValueError(f"bad tool: {item!r}")
        if not (isinstance(params, dict) and all(isinstance(k, str) and isinstance(v, str) for k, v in params.items())):
            raise ValueError(f"bad params for tool {name}")
        tools.append({"name": name, "description": description, "params": params})
    return tools


class Bridge:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.phone: Phone | None = None
        self._system_prompt = (HERE / "system_prompt.md").read_text(encoding="utf-8").strip()
        # /mcp shares a port with /phone, so it gets its own secret that only Claude Code is given.
        self._mcp_secret = secrets.token_urlsafe(32)
        self._mcp_config = settings.runtime_dir / "mcp.json"

        self._mcp = Server("phone", on_list_tools=self._list_tools, on_call_tool=self._call_tool)
        self._mcp_sessions = StreamableHTTPSessionManager(app=self._mcp, stateless=True, json_response=True)

        self.app = Starlette(
            routes=[
                WebSocketRoute("/phone", self._phone_endpoint),
                Route("/mcp", endpoint=_Asgi(self._mcp_endpoint)),
            ],
            lifespan=self._lifespan,
        )

    @contextlib.asynccontextmanager
    async def _lifespan(self, _app: Starlette):
        self.settings.runtime_dir.mkdir(parents=True, exist_ok=True)
        config = {
            "mcpServers": {
                "phone": {
                    "type": "http",
                    "url": f"http://127.0.0.1:{self.settings.port}/mcp",
                    "headers": {"Authorization": f"Bearer {self._mcp_secret}"},
                }
            }
        }
        self._mcp_config.write_text(json.dumps(config), encoding="utf-8")
        with contextlib.suppress(OSError):
            self._mcp_config.chmod(0o600)
        async with self._mcp_sessions.run():
            try:
                yield
            finally:
                if self.phone is not None:
                    await self.phone.end_session()
                with contextlib.suppress(OSError):
                    self._mcp_config.unlink()

    # --- MCP side: what Claude Code sees -------------------------------------------------

    async def _mcp_endpoint(self, scope, receive, send) -> None:
        headers = dict(scope.get("headers") or [])
        given = headers.get(b"authorization", b"").decode("latin-1")
        if not hmac.compare_digest(given, f"Bearer {self._mcp_secret}"):
            await PlainTextResponse("unauthorized", status_code=401)(scope, receive, send)
            return
        await self._mcp_sessions.handle_request(scope, receive, send)

    async def _list_tools(self, _ctx: Any, _params: Any) -> types.ListToolsResult:
        phone = self.phone
        return types.ListToolsResult(
            tools=[
                types.Tool(
                    name=tool["name"],
                    description=tool["description"],
                    input_schema={
                        "type": "object",
                        "properties": {k: {"type": "string", "description": v} for k, v in tool["params"].items()},
                        "required": list(tool["params"]),
                    },
                )
                for tool in (phone.tools if phone else [])
            ]
        )

    async def _call_tool(self, _ctx: Any, params: types.CallToolRequestParams) -> types.CallToolResult:
        phone = self.phone
        if phone is None:
            text, is_error = "The phone is not connected.", True
        else:
            text, is_error = await phone.call_tool(params.name, dict(params.arguments or {}))
        return types.CallToolResult(content=[types.TextContent(type="text", text=text)], is_error=is_error)

    # --- Phone side ----------------------------------------------------------------------

    async def _phone_endpoint(self, ws: WebSocket) -> None:
        given = ws.headers.get("authorization", "")
        if not hmac.compare_digest(given.encode(), f"Bearer {self.settings.token}".encode()):
            await ws.close(code=4401)
            return
        await ws.accept()

        previous, phone = self.phone, Phone(ws, self.settings.tool_timeout)
        self.phone = phone
        if previous is not None:  # one phone at a time; a new connection replaces the old one
            with contextlib.suppress(Exception):
                await previous.ws.close(code=4409)

        turn: asyncio.Task[None] | None = None
        try:
            while True:
                message = json.loads(await ws.receive_text())
                kind = message.get("type")
                if kind == "hello":
                    phone.tools = parse_tools(message.get("tools"))
                elif kind == "session_start":
                    turn = await _cancel(turn)
                    await phone.end_session()
                    await self._start_session(phone)
                elif kind == "user":
                    # Runs beside this loop: tool results for the turn arrive on this socket.
                    turn = await _cancel(turn)
                    turn = asyncio.create_task(self._run_turn(phone, str(message.get("text", ""))))
                elif kind == "tool_result":
                    phone.resolve(str(message.get("id")), str(message.get("text", "")), bool(message.get("is_error")))
                elif kind == "session_end":
                    turn = await _cancel(turn)
                    await phone.end_session()
        except WebSocketDisconnect:
            pass
        except (ValueError, AttributeError) as e:
            log.warning("bad message from phone: %s", e)
            with contextlib.suppress(Exception):
                await ws.close(code=4400)
        finally:
            await _cancel(turn)
            phone.fail_pending()
            await phone.end_session()
            if self.phone is phone:
                self.phone = None

    async def _start_session(self, phone: Phone) -> None:
        session = ClaudeSession(self.settings, self._mcp_config, self._system_prompt)
        try:
            await session.start()
        except ClaudeError as e:
            log.error("claude did not start: %s", e)
            return  # reported to the phone on its next turn
        phone.session = session

    async def _run_turn(self, phone: Phone, text: str) -> None:
        try:
            if phone.session is None:
                await self._start_session(phone)
            if phone.session is None:
                raise ClaudeError("internal", "Serverda Claude Code ishga tushmadi.")
            reply = await phone.session.turn(text)
            await phone.send({"type": "reply", "text": reply})
        except ClaudeError as e:
            log.error("turn failed: %s", e)
            await phone.end_session()
            with contextlib.suppress(Exception):
                await phone.send({"type": "error", "code": e.code, "message": e.spoken})


class _Asgi:
    """Lets a plain ASGI callable be used as a Starlette Route endpoint for every method."""

    def __init__(self, handler) -> None:
        self._handler = handler

    async def __call__(self, scope, receive, send) -> None:
        await self._handler(scope, receive, send)


async def _cancel(task: asyncio.Task[None] | None) -> None:
    if task is not None and not task.done():
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task
    return None


def load_env_file(path: Path) -> None:
    """Reads KEY=VALUE lines into the environment without overriding what is already set."""
    if not path.exists():
        return
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, _, value = line.partition("=")
            os.environ.setdefault(key.strip(), value.strip())


def main() -> None:
    logging.basicConfig(level=os.environ.get("BRIDGE_LOG", "INFO"), format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    load_env_file(HERE / ".env")
    settings = Settings.from_env()
    if any(os.environ.get(name) for name in API_KEY_ENV):
        log.info("An Anthropic API key is set in the environment; it is not passed to Claude Code.")
    uvicorn.run(Bridge(settings).app, host=settings.host, port=settings.port, log_level="info")


if __name__ == "__main__":
    sys.exit(main())
