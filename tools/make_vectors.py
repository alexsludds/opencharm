#!/usr/bin/env python3
"""Make byte-for-byte vectors for opencharm's Kotlin Muse port from Meta's
own Python SDK (github.com/facebookincubator/muse-gadget-sdk, linux/).

    python3 tools/make_vectors.py /path/to/muse-gadget-sdk > muse-core/src/test/resources/muse-vectors.json

Keys and nonces are fixed, so the output only changes if the SDK does.
"""
import base64
import hashlib
import json
import sys
from pathlib import Path

sdk = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(sdk / "linux" / "src"))

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from musegadget import ble_framing, pairing
from musegadget.noise import envelope, framing, noise_xx, transport
from musegadget.noise.envelope import (ApplicationRequest, ApplicationResponse, BodyChunk, Header, Reset,
                                       ResetCode, ServiceFrame, ServiceType)


def h(b: bytes) -> str:
    return b.hex()


def seeded(label: str, n: int) -> bytes:
    out = b""
    i = 0
    while len(out) < n:
        out += hashlib.sha256(f"{label}/{i}".encode()).digest()
        i += 1
    return out[:n]


def p256(label: str):
    scalar = int.from_bytes(seeded(label, 32), "big") % (ec.SECP256R1().key_size and
                                                          0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551)
    key = ec.derive_private_key(scalar, ec.SECP256R1())
    point = key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    return key, scalar.to_bytes(32, "big"), point


vectors = {}

# --- BLE framing -------------------------------------------------------------
msg = bytes(range(256)) * 2
vectors["ble_framing"] = [
    {"mtu": mtu, "data": h(data), "packets": [h(p) for p in ble_framing.encode_chunks(data, mtu)]}
    for mtu, data in [(23, b""), (23, b"hi"), (23, msg[:40]), (185, msg), (517, msg)]
]

# --- Pairing v5 ----------------------------------------------------------------
dev_key, dev_scalar, dev_point = p256("device")
mob_key, _, mob_point = p256("mobile")
dev_nonce = seeded("device-nonce", 16)
mob_nonce = seeded("mobile-nonce", 16)
ident = {"node_id": "gadget-a1b2c3", "device_id": "hatch-link:02:11:22:a1:b2:c3", "mac": "02:11:22:a1:b2:c3",
         "firmware_version": "opencharm-0.1"}
session = pairing.PairingSession(**ident, sdk_token="sdk_test_token", clock=lambda: 0.0,
                                 generate_key=lambda: dev_key, random_bytes=lambda n: dev_nonce[:n])
hello = {"action": "pairing_client_hello", "version": 5, "pairing_auth": "none", "pairing_policy": "confirm_app",
         "mobile_pub": pairing.b64url_encode(mob_point), "mobile_nonce": pairing.b64url_encode(mob_nonce)}
ready = session.handle_hello(hello)

# The phone's side, from the same key schedule.
ecdh = mob_key.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), dev_point))
th = pairing.b64url_decode(ready["transcript_hash"])
m_tx, m_rx, sid = pairing.derive_session_keys(ecdh, mob_nonce, dev_nonce, th)
sid64 = pairing.b64url_encode(sid)


def phone_record(counter: int, plaintext: str) -> dict:
    sealed = AESGCM(m_tx).encrypt(pairing.record_nonce(0, counter), plaintext.encode(),
                                  pairing.record_aad(sid64, 0, counter))
    return {"type": "pairing_encrypted", "session_id": sid64, "counter": str(counter),
            "ciphertext": pairing.b64url_encode(sealed[:-16]), "tag": pairing.b64url_encode(sealed[-16:])}


finished = phone_record(0, json.dumps({"action": "pairing_client_finished"}, separators=(",", ":")))
assert session.decrypt(finished) == '{"action":"pairing_client_finished"}'
gen = session.handle_client_finished({"action": "pairing_client_finished"})
confirmed = session.encrypt_status("pairing_confirmed", gen)
provision_plain = json.dumps({"action": "provision_v2", "ssid": "", "password": "", "access_token": "acc",
                              "refresh_token": "ref", "token_type": "device", "username": "u",
                              "api_url": "", "api_url_v2": "https://api.muse.ai", "noise_host": "hatch.metaaivm.com",
                              "preferred_vm_id": "vm-1"}, separators=(",", ":"))
provision = phone_record(1, provision_plain)
assert session.decrypt(provision) == provision_plain
wifi = session.encrypt_status("wifi_connecting", session.mark_provisioning())

vectors["pairing"] = {
    "identity": ident,
    "sdk_token": "sdk_test_token",
    "device_scalar": h(dev_scalar), "device_point": h(dev_point), "device_nonce": h(dev_nonce),
    "hello": hello,
    "ready": ready,
    "device_info": session.device_info(),
    "records_to_device": [{"envelope": finished, "plaintext": '{"action":"pairing_client_finished"}'},
                          {"envelope": provision, "plaintext": provision_plain}],
    "records_from_device": [{"envelope": confirmed}, {"envelope": wifi}],
}

# --- Noise XX ------------------------------------------------------------------
def x_pair(label: str):
    k = x25519.X25519PrivateKey.from_private_bytes(seeded(label, 32))
    return noise_xx._X25519KeyPair(k, k.public_key().public_bytes(serialization.Encoding.Raw,
                                                                    serialization.PublicFormat.Raw))

keys = {"i": [x_pair("ie"), x_pair("is")], "r": [x_pair("re"), x_pair("rs")]}
queue = []
noise_xx._generate_x25519_key_pair = lambda: queue.pop(0)
queue[:] = [keys["i"][0]]
ini = noise_xx.NoiseXXInitiator(); ini.initialize()
m1 = ini.write_message1()
queue[:] = [keys["r"][0], keys["r"][1]]
resp = noise_xx.NoiseXXResponder(payload=b""); resp.initialize()
m2 = resp.read_message1_and_write_message2(m1)
ini.read_message2(m2)
queue[:] = [keys["i"][1]]
m3 = ini.write_message3()
resp.read_message3(m3)
hh = ini.handshake_hash()
i_send, i_recv = ini.split()
r_send, r_recv = resp.split()

ids = iter([0x1122334455667788, -2, 7, 8, 9, 10, 11, 12])
framing._random_int64 = lambda: next(ids)
t_ini = transport.NoiseTransport(i_send, i_recv)
req = t_ini.encrypt_http_request("POST", "/chat/stream", b'{"message":"hi"}', service="daemon",
                                 headers=[Header("Content-Type", "application/json"), Header("x-app-id", "musegadget")])
ctl = t_ini.start_stream_request("POST", "/api/gadget/control", service="gadget")
chunk = t_ini.encrypt_body_chunk(ctl.stream_id, b"\x05\x00\x00\x00hello", service="gadget")
rst = t_ini.encrypt_reset(req.stream_id, reason="request ended")

def server_frames(frame):
    return [r_send.encrypt_with_ad(b"", f)
            for f in framing.encode_noise_frames(transport.encode_response_envelope(frame), chunk_id=next(ids))]

s1 = server_frames(ServiceFrame.response(1, ApplicationResponse(200, [Header("content-type", "application/json")],
                                                                    b'{"ok":true}', True)))
big = bytes((i * 7) & 0xff for i in range(70000))
s2 = server_frames(ServiceFrame.body_chunk(2, BodyChunk(big, False)))
s3 = server_frames(ServiceFrame.reset(2, Reset(ResetCode.TIMEOUT, "slow")))

vectors["noise"] = {
    "initiator_ephemeral": h(seeded("ie", 32)), "initiator_static": h(seeded("is", 32)),
    "responder_ephemeral": h(seeded("re", 32)), "responder_static": h(seeded("rs", 32)),
    "msg1": h(m1), "msg2": h(m2), "msg3": h(m3), "handshake_hash": h(hh),
    "client_frames": {
        "request": {"stream_id": req.stream_id, "frames": [h(f) for f in req.frames]},
        "control_open": {"stream_id": ctl.stream_id, "frames": [h(f) for f in ctl.frames]},
        "control_chunk": [h(f) for f in chunk],
        "reset": [h(f) for f in rst],
    },
    "chunk_ids": [0x1122334455667788, -2, 7, 8],
    "server_frames": [
        {"frames": [h(f) for f in s1], "kind": "response", "stream_id": 1, "status": 200, "body": h(b'{"ok":true}'), "end": True},
        {"frames": [h(f) for f in s2], "kind": "body_chunk", "stream_id": 2, "body_sha256": hashlib.sha256(big).hexdigest(), "end": False},
        {"frames": [h(f) for f in s3], "kind": "reset", "stream_id": 2, "code": 2, "reason": "slow"},
    ],
}

# --- Envelopes with odd values --------------------------------------------------
vectors["envelope"] = [
    {"name": "negative status", "hex": h(envelope.encode_service_frame(ServiceFrame.response(
        9, ApplicationResponse(-1, [], b"", False)))), "kind": "response", "stream_id": 9, "status": -1},
    {"name": "large stream id", "hex": h(envelope.encode_service_frame(ServiceFrame.body_chunk(
        (1 << 62) + 5, BodyChunk(b"x", True)))), "kind": "body_chunk", "stream_id": (1 << 62) + 5},
    {"name": "service request gadget", "hex": h(envelope.encode_service_request(
        envelope.ServiceRequest(ServiceType.SERVICE_GADGET, b"abc"))), "service": 6, "payload": h(b"abc")},
]

json.dump(vectors, sys.stdout, indent=1, sort_keys=True)
print()
