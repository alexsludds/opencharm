#!/usr/bin/env python3
"""A local stand-in for a Muse VM, built on Meta's own Python SDK, for
opencharm's interop test. It speaks the server side of /v1/noise: the SDK's
Noise XX responder, its framing and its envelopes.

    python3 tools/fake_vm.py /path/to/muse-gadget-sdk PORT_FILE REPORT_FILE

Writes its port to PORT_FILE, serves one session, then writes a JSON report
of what it saw to REPORT_FILE and exits.
"""
import asyncio
import base64
import json
import struct
import sys
import uuid
from pathlib import Path

sdk = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(sdk / "linux" / "src"))

import websockets
from musegadget.noise import framing, transport, NoiseXXResponder
from musegadget.noise.envelope import ApplicationResponse, BodyChunk, ServiceFrame, ServiceType
from musegadget.noise.framing import NoiseFrameDecoder

TOKEN = "vm-token-123"
report = {"errors": [], "requests": [], "register": None, "invoke_result": None, "chat_message": None}


def is_uuid(value):
    try:
        return str(uuid.UUID(value)) == value.lower()
    except (ValueError, TypeError, AttributeError):
        return False


def msg(obj):
    data = json.dumps(obj, separators=(",", ":")).encode()
    return struct.pack("<I", len(data)) + data


async def session(ws):
    try:
        auth = ws.request.headers.get("Authorization")
        if auth != f"Bearer {TOKEN}":
            report["errors"].append(f"bad auth header {auth!r}")
        report["path"] = ws.request.path
        resp = NoiseXXResponder(); resp.initialize()
        m1 = await ws.recv()
        await ws.send(resp.read_message1_and_write_message2(m1))
        resp.read_message3(await ws.recv())
        send, recv = resp.split()
        decoder = NoiseFrameDecoder()
        lock = asyncio.Lock()

        async def out(frame):
            async with lock:
                for f in framing.encode_noise_frames(transport.encode_response_envelope(frame)):
                    await ws.send(send.encrypt_with_ad(b"", f))

        control_id = None
        control_buf = b""
        subscribe_id = None
        chats = {""}  # the main chat always exists
        uploads = {}
        sub_ready = asyncio.Event()
        done = asyncio.Event()

        async def handle_control(m):
            nonlocal control_id
            if m.get("method") == "link.register":
                report["register"] = m
                await out(ServiceFrame.body_chunk(control_id, BodyChunk(msg({"id": m["id"], "ok": True}))))
                await out(ServiceFrame.body_chunk(control_id, BodyChunk(msg({
                    "method": "link.invoke", "id": "inv-1", "command": "charm.show",
                    "params": {"text": "hi"}, "timeout_ms": 5000}))))
            elif m.get("method") == "link.result":
                report["invoke_result"] = m

        async for raw in ws:
            plain = recv.decrypt_with_ad(b"", raw)
            whole = decoder.decode(plain)
            if whole is None:
                continue
            req = transport.decode_request_envelope(whole)
            sid, kind, val = req.stream_id, req.kind, req.value
            if kind == "request":
                headers = {h.key: h.value for h in val.headers}
                report["requests"].append({"verb": val.verb, "path": val.path, "stream_id": sid,
                                           "app_id": headers.get("x-app-id")})
                if val.path == "/api/gadget/control":
                    control_id = sid
                    await out(ServiceFrame.response(sid, ApplicationResponse(200, [], b"", False)))
                elif val.path == "/api/gadget/me":
                    await out(ServiceFrame.response(sid, ApplicationResponse(
                        200, [], json.dumps({"result": {"muse_name": "Testy"}}).encode(), True)))
                elif val.path == "/chat/subscribe" and (json.loads(val.body or b"{}").get("session_id") or "") not in chats:
                    # Like Muse: a side chat doesn't exist until its first message.
                    await out(ServiceFrame.response(sid, ApplicationResponse(404, [], b"", True)))
                elif val.path == "/chat/subscribe":
                    subscribe_id = sid
                    await out(ServiceFrame.response(sid, ApplicationResponse(200, [], b"", False)))
                    sub_ready.set()
                elif val.path == "/chat/stream" and not val.end_body:
                    uploads[sid] = b""  # a voice note: its body follows in chunks
                elif val.path == "/chat/stream":
                    report["chat_message"] = json.loads(val.body)
                    await out(ServiceFrame.response(sid, ApplicationResponse(
                        200, [], json.dumps({"result": {"message_id": "u1", "session_id": "s1"}}).encode(), True)))
                    await sub_ready.wait()
                    events = [
                        {"type": "event", "event": "agent.status", "payload": {"activity_code": "thinking", "activity_text": "Checking your inbox"}},
                        {"type": "event", "event": "delta.message_start", "payload": {"message_id": "a1", "reply_to_message_id": "u1"}},
                        {"type": "event", "event": "delta.text_append", "payload": {"message_id": "a1", "text": "Hel"}},
                        {"type": "ping"},
                        {"type": "event", "event": "delta.text_append", "payload": {"message_id": "a1", "text": "lo"}},
                        {"type": "event", "event": "delta.message_done", "payload": {"message_id": "a1", "display_text": "Hello"}},
                    ]
                    blob = "".join(json.dumps(e) + "\n" for e in events).encode()
                    # Split mid-line to check reassembly.
                    for i in range(0, len(blob), 37):
                        await out(ServiceFrame.body_chunk(subscribe_id, BodyChunk(blob[i:i + 37])))
                else:
                    await out(ServiceFrame.response(sid, ApplicationResponse(404, [], b"", True)))
            elif kind == "body_chunk" and sid == control_id:
                control_buf += val.data
                while len(control_buf) >= 4:
                    (n,) = struct.unpack_from("<I", control_buf)
                    if len(control_buf) < 4 + n:
                        break
                    m = json.loads(control_buf[4:4 + n]); control_buf = control_buf[4 + n:]
                    await handle_control(m)
            elif kind == "body_chunk" and sid in uploads:
                uploads[sid] += val.data
                if val.end_body:
                    note = json.loads(uploads.pop(sid))
                    report["voice_note"] = {k: v for k, v in note.items() if k != "items"}
                    report["voice_bytes"] = len(base64.b64decode(note["items"][0]["data_base64"]))
                    good = is_uuid(note.get("session_id"))
                    if good:
                        chats.add(note["session_id"])
                    await out(ServiceFrame.response(sid, ApplicationResponse(
                        200 if good else 400, [], json.dumps({"result": {"message_id": "u2"}}).encode() if good else b"", True)))
            elif kind == "reset":
                report["requests"].append({"reset": sid, "reason": val.reason})
                if sid == subscribe_id:
                    report["subscribe_reset"] = True
    except websockets.ConnectionClosed:
        pass
    except Exception as exc:  # noqa
        report["errors"].append(repr(exc))


async def main():
    finished = asyncio.Event()

    async def handler(ws):
        await session(ws)
        finished.set()

    async with websockets.serve(handler, "127.0.0.1", 0) as server:
        port = server.sockets[0].getsockname()[1]
        Path(sys.argv[2]).write_text(str(port))
        try:
            await asyncio.wait_for(finished.wait(), 60)
        except asyncio.TimeoutError:
            report["errors"].append("timeout")
    Path(sys.argv[3]).write_text(json.dumps(report))

asyncio.run(main())
