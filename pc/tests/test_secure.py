"""Attacks the real phone-side security code (Secure.kt) using the PC's own code.

Start the SecurePhone unit test (android/app/src/test) with NM_SECURE_PORT and NM_CODE_FILE
set, then run:  python test_secure.py PORT CODE_FILE
"""
import os
import socket
import struct
import sys
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import secure as S

PORT, CODE_FILE = int(sys.argv[1]), sys.argv[2]
results = []
state = {}


def dial():
    s = socket.create_connection(("127.0.0.1", PORT), timeout=6)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    return s


def check(name, fn):
    try:
        ok, note = bool(fn()), ""
    except Exception as e:
        ok, note = False, repr(e)
    results.append(ok)
    print("PASS" if ok else "FAIL", name, note, flush=True)


def raises(kind, fn, reason=None):
    try:
        fn()
    except kind as e:
        return reason is None or getattr(e, "reason", None) == reason
    return False


def phone_code():
    with open(CODE_FILE) as f:
        return f.read()


def session():
    s = S.connect(dial(), "pc1", state["key"])
    assert s.recv() == b"welcome"
    return s


def pair_ok():
    seen = []
    _, name, state["key"] = S.pair(dial(), "pc1", "My PC", lambda c, n: seen.append(c) or True)
    time.sleep(0.2)
    return name == "Test Phone" and phone_code() == seen[0] and len(seen[0]) == 6


def session_ok():
    s = session()
    ok = True
    for i in range(50):
        s.send(f"m{i}".encode())
        ok &= s.recv() == f"echo m{i}".encode()
    s.send(b"big")
    ok &= s.recv() == bytes((i * 7) & 255 for i in range(3_000_000))
    s.send(b"bye")
    return ok


def udp(mutate=None, replay=False):
    s = session()
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.settimeout(3)
    packet = s.ping()
    if mutate:
        packet = mutate(packet)

    def go():
        s.send(b"ping")
        u.sendto(packet, ("127.0.0.1", PORT))
        return s.recv()

    answer = go()
    if replay:
        u.recv(2000)
        answer = go()
    audio = u.recv(2000) if answer == b"ping true" else None
    s.send(b"bye")
    return answer, audio, s


def udp_ok():
    answer, audio, s = udp()
    good = s.open_audio(audio) == (41, 1, b"hello pcm")
    flipped = [audio[:i] + bytes([audio[i] ^ 1]) + audio[i + 1:] for i in range(len(audio))]
    return answer == b"ping true" and good and not any(map(s.open_audio, flipped)) and b"hello" not in audio


def tampered_record():
    s = session()
    sealed = s._send.encrypt(struct.pack(">4xQ", 0), b"hi", None)
    s.sock.sendall(struct.pack(">I", len(sealed)) + bytes([sealed[0] ^ 1]) + sealed[1:])
    return raises((S.SecureError, OSError), s.recv)


class Tap:
    """Records what the PC sends, as an eavesdropper on the Wi-Fi would."""

    def __init__(self, sock):
        self.sock, self.sent = sock, b""

    def sendall(self, data):
        self.sent += data
        self.sock.sendall(data)

    def recv(self, n):
        return self.sock.recv(n)


def replayed_session():
    tap = Tap(dial())
    s = S.connect(tap, "pc1", state["key"])
    s.recv()
    s.send(b"bye")
    r = dial()
    r.sendall(tap.sent)
    S.recv_msg(r, S.HELLO_OK, 3)
    try:
        return r.recv(100) == b""      # hung up on, without any session data
    except ConnectionError:
        return True


def copied_id():
    """Knows the PC's ID but not its key. Skips its own check of the phone, as an attacker would."""
    s = dial()
    S.send_msg(s, S.HELLO, b"pc1", os.urandom(32), S.public_bytes(S.new_key()))
    S.recv_msg(s, S.HELLO_OK, 3)
    S.send_msg(s, S.FINISH, os.urandom(32))
    try:
        return s.recv(100) == b""
    except ConnectionError:
        return True


def impostor_phone():
    a, b = socket.socketpair()
    S.send_msg(b, S.HELLO_OK, os.urandom(32), S.public_bytes(S.new_key()), os.urandom(32))
    return raises(S.SecureError, lambda: S.connect(a, "pc1", state["key"]))


def bad_commitment():
    a, b = socket.socketpair()
    S.send_msg(b, S.COMMIT, b"p", b"n", S.public_bytes(S.new_key()), os.urandom(32))
    S.send_msg(b, S.OPEN, os.urandom(32))
    asked = []
    return raises(S.SecureError, lambda: S.pair(a, "x", "x", lambda *c: asked.append(c) or True)) and not asked


def mitm_codes_differ():
    """Someone in the middle pairs separately with each side: the two screens must disagree."""
    a, b = socket.socketpair()
    codes = []

    def middle():
        _, _, pk_a = S.recv_msg(b, S.PAIR, 3)
        pk, nb = S.public_bytes(S.new_key()), os.urandom(32)
        S.send_msg(b, S.COMMIT, b"phone1", b"Test Phone", pk, S.mac(nb, b"commit", pk, pk_a))
        S.recv_msg(b, S.NONCE, 1)
        S.send_msg(b, S.OPEN, nb)

    threading.Thread(target=middle, daemon=True).start()
    raises(S.Denied, lambda: S.pair(a, "pc1", "My PC", lambda c, n: codes.append(c) and False))
    raises(S.Denied, lambda: S.pair(dial(), "pc1", "deny me", lambda c, n: True))
    return len(codes) == 1 and codes[0] != phone_code()


def bad_point():
    s = dial()
    S.send_msg(s, S.PAIR, b"pc9", b"x", b"\x04" + os.urandom(64))
    S.recv_msg(s, S.COMMIT, 4)
    S.send_msg(s, S.NONCE, os.urandom(32))
    S.recv_msg(s, S.OPEN, 1)
    return raises((S.SecureError, OSError), lambda: S.recv_msg(s, S.CONFIRM, 1))


def garbage():
    for data in (b"\xff" * 64, bytes(4), b"\x00\x00\x00\x05\x01\xff\xff\x00\x00", os.urandom(500)):
        s = dial()
        s.sendall(data)
        s.close()
    return session_ok()


def pc_reject():
    refused = raises(S.Denied, lambda: S.pair(dial(), "pc3", "x", lambda c, n: False))
    return refused and raises(S.Denied, lambda: S.connect(dial(), "pc3", os.urandom(32)), "unpaired")


check("unpaired PC is refused",
      lambda: raises(S.Denied, lambda: S.connect(dial(), "pc1", os.urandom(32)), "unpaired"))
check("pairing works, same 6-digit code on both", pair_ok)
check("paired session: 50 messages + 3 MB record", session_ok)
check("COPIED PC ID without the key is refused", copied_id)
check("recorded session cannot be replayed", replayed_session)
check("impostor phone is refused by the PC", impostor_phone)
check("false commitment aborts before showing a code", bad_commitment)
check("machine in the middle: codes differ", mitm_codes_differ)
check("phone-side Deny is reported",
      lambda: raises(S.Denied, lambda: S.pair(dial(), "pc2", "deny me", lambda c, n: True), "rejected"))
check("PC-side reject leaves the phone unpaired", pc_reject)
check("UDP audio is encrypted, any flipped byte refused", udp_ok)
check("forged UDP ping refused", lambda: udp(lambda p: p[:-1] + bytes([p[-1] ^ 1]))[0] == b"ping false")
check("replayed UDP ping refused", lambda: udp(replay=True)[0] == b"ping false")
check("tampered TCP record refused", tampered_record)
check("off-curve public key refused", bad_point)
check("garbage does not break the phone", garbage)
stop = dial()
S.send_msg(stop, 99)
stop.close()
print(f"{sum(results)}/{len(results)} passed")
sys.exit(not all(results))
