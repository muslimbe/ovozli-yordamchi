"""Stands in for `claude -p` in tests. Speaks just enough of the stream-json contract.

What it does with each user message:
  "tool <name> <json>"  calls that tool on the MCP server from --mcp-config, replies with its result
  "tools"               replies with the tool names the MCP server lists
  "env"                 replies whether an Anthropic API key reached this process
  "limit"               fails the turn the way a subscription limit does
  "stall"               prints nothing more
  anything else         echoes it back
"""

import asyncio
import json
import os
import sys

from mcp import ClientSession
from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client


def mcp_server() -> dict:
    path = sys.argv[sys.argv.index("--mcp-config") + 1]
    with open(path, encoding="utf-8") as f:
        return json.load(f)["mcpServers"]["phone"]


async def with_mcp(action):
    server = mcp_server()
    async with create_mcp_http_client(headers=server["headers"]) as http:
        async with streamable_http_client(server["url"], http_client=http) as (read, write):
            async with ClientSession(read, write) as session:
                await session.initialize()
                return await action(session)


async def handle(text: str) -> dict:
    if text.startswith("tool "):
        _, name, raw = text.split(" ", 2)
        result = await with_mcp(lambda s: s.call_tool(name, json.loads(raw)))
        body = " ".join(c.text for c in result.content if c.type == "text")
        return {"result": f"{'error' if result.is_error else 'ok'}: {body}"}
    if text == "tools":
        listed = await with_mcp(lambda s: s.list_tools())
        return {"result": ",".join(t.name for t in listed.tools)}
    if text == "env":
        present = any(os.environ.get(k) for k in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"))
        return {"result": "key=present" if present else "key=absent"}
    if text == "limit":
        return {"result": "Claude usage limit reached. Your limit will reset at 5pm.", "is_error": True}
    if text == "stall":
        await asyncio.sleep(3600)
    return {"result": f"echo: {text}"}


def emit(event: dict) -> None:
    sys.stdout.write(json.dumps(event) + "\n")
    sys.stdout.flush()


def main() -> None:
    emit({"type": "system", "subtype": "init"})
    for line in sys.stdin:
        message = json.loads(line)
        text = message["message"]["content"][0]["text"]
        outcome = asyncio.run(handle(text))
        emit({"type": "result", "subtype": "success", "is_error": False, **outcome})


if __name__ == "__main__":
    main()
