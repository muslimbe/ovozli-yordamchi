"""Checks a running bridge end to end with the real Claude Code, without a phone.

Pretends to be the phone: announces the tools, answers tool calls with canned data, sends a
few Uzbek commands and prints each reply with its timing. Uses the subscription a little.

    uv run python live_check.py [ws://127.0.0.1:8787/phone]

The token is read from BRIDGE_TOKEN or server/.env.
"""

import asyncio
import json
import os
import sys
import time

import websockets

from bridge import HERE, load_env_file

TOOLS = [
    {"name": "find_contact", "description": "Search the phone's contacts by name. Returns candidates with a ref.",
     "params": {"name": "Contact name in its base form"}},
    {"name": "call_contact", "description": "Queue a phone call to a contact. It starts right after your reply is spoken.",
     "params": {"ref": "A ref returned by find_contact"}},
    {"name": "navigate", "description": "Queue a route in Yandex Navigator. It opens right after your reply is spoken.",
     "params": {"destination": "Place name or address"}},
]

ANSWERS = {
    "find_contact": 'ref=c1 name="Ali aka" match=exact',
    "call_contact": "Call to Ali aka: queued, it starts right after your reply.",
    "navigate": "Route is queued in Yandex Navigator.",
}


async def say(ws, text: str) -> None:
    started = time.monotonic()
    await ws.send(json.dumps({"type": "user", "text": text}))
    while True:
        frame = json.loads(await asyncio.wait_for(ws.recv(), 120))
        if frame["type"] == "tool_call":
            print(f"    tool: {frame['name']} {json.dumps(frame['input'], ensure_ascii=False)}")
            await ws.send(json.dumps({"type": "tool_result", "id": frame["id"], "text": ANSWERS[frame["name"]]}))
        else:
            print(f"  > {text}\n  < [{time.monotonic() - started:.1f}s] {json.dumps(frame, ensure_ascii=False)}")
            return


async def main() -> None:
    load_env_file(HERE / ".env")
    url = sys.argv[1] if len(sys.argv) > 1 else f"ws://127.0.0.1:{os.environ.get('BRIDGE_PORT', '8787')}/phone"
    headers = {"Authorization": f"Bearer {os.environ['BRIDGE_TOKEN']}"}
    async with websockets.connect(url, additional_headers=headers) as ws:
        await ws.send(json.dumps({"type": "hello", "tools": TOOLS}))
        for conversation in (["Ali akaga telefon qil"], ["Chorsu bozoriga navigator yoq"], ["Salom, ikki karra ikki nechchi?"]):
            await ws.send(json.dumps({"type": "session_start"}))
            for text in conversation:
                await say(ws, text)
            await ws.send(json.dumps({"type": "session_end"}))


if __name__ == "__main__":
    asyncio.run(main())
