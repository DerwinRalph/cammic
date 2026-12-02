"""Pairing and encryption shared by the PC and the phone (see Secure.kt for the other half).

Every handshake message is: u32 length, type byte, then fields, each u16 length + bytes.

Pairing (once; "numeric comparison", as Bluetooth does it):
  PC    -> PAIR         pc_id, pc_name, pkA
  phone -> COMMIT       phone_id, phone_name, pkB, HMAC(Nb, pkB | pkA)
  PC    -> NONCE        Na
  phone -> OPEN         Nb
  Both show a 6-digit code derived from all of the above. The commitment stops a machine in
  the middle from searching for keys that make the two codes match. Each side sends
  CONFIRM, a MAC, once its own user accepts, and stores the key only after both have.

Session (every connection; fresh keys each time):
  PC    -> HELLO        pc_id, nonce, ephemeral key
  phone -> HELLO_OK     nonce, ephemeral key, MAC      proves the phone holds the paired key
  PC    -> FINISH       MAC                            proves the PC does
A copied pc_id is useless without the paired key.

After that the TCP connection carries AES-256-GCM records, and UDP packets are sealed with
their own keys.
"""
import hashlib
import hmac
import os
import socket
import struct
import threading

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

PAIR, COMMIT, NONCE, OPEN, CONFIRM, REJECT = 1, 2, 3, 4, 5, 6
HELLO, HELLO_OK, FINISH, DENY = 10, 11, 12, 13
MAX_HANDSHAKE = 2048
MAX_RECORD = 8 * 1024 * 1024
LABEL = b"NMIC2"


class SecureError(Exception):
    pass


class Denied(SecureError):
    """The phone refused; .reason is 'unpaired', 'busy' or 'rejected'."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


# ---------- primitives ----------

def pack(*fields):
    return b"".join(struct.pack(">H", len(f)) + f for f in fields)


def mac(key, *parts):
    return hmac.new(key, pack(*parts), hashlib.sha256).digest()


def hkdf(secret, salt, info, length):
    prk = hmac.new(salt, secret, hashlib.sha256).digest()
    out, block, i = b"", b"", 1
    while len(out) < length:
        block = hmac.new(prk, block + info + bytes([i]), hashlib.sha256).digest()
        out += block
        i += 1
    return out[:length]


def new_key():
    return ec.generate_private_key(ec.SECP256R1())


def public_bytes(key):
    return key.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)


def shared(key, peer):
    try:
        point = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), peer)
    except ValueError as e:            # includes "not on the curve"
        raise SecureError("bad public key") from e
    return key.exchange(ec.ECDH(), point)


# ---------- handshake framing ----------

def read_exact(sock, n):
    data = bytearray()
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise SecureError("connection closed")
        data += chunk
    return bytes(data)


def send_msg(sock, kind, *fields):
    body = bytes([kind]) + pack(*fields)
    sock.sendall(struct.pack(">I", len(body)) + body)


def recv_msg(sock, expected, count):
    (length,) = struct.unpack(">I", read_exact(sock, 4))
    if not 1 <= length <= MAX_HANDSHAKE:
        raise SecureError("bad message length")
    body = read_exact(sock, length)
    fields, i = [], 1
    while i < length:
        if i + 2 > length:
            raise SecureError("truncated message")
        (n,) = struct.unpack_from(">H", body, i)
        if i + 2 + n > length:
            raise SecureError("truncated message")
        fields.append(body[i + 2:i + 2 + n])
        i += 2 + n
    if body[0] == DENY:
        raise Denied(fields[0].decode("utf-8", "replace") if fields else "denied")
    if body[0] == REJECT:
        raise Denied("rejected")
    if body[0] != expected or len(fields) != count:
        raise SecureError("unexpected message")
    return fields


# ---------- pairing and session ----------

def pair(sock, pc_id, pc_name, confirm):
    """Pair with the phone. confirm(code, phone_name) asks the user; returns (phone_id, name, key)."""
    key = new_key()
    pk_a = public_bytes(key)
    send_msg(sock, PAIR, pc_id.encode(), pc_name.encode(), pk_a)
    phone_id, phone_name, pk_b, commitment = recv_msg(sock, COMMIT, 4)
    n_a = os.urandom(32)
    send_msg(sock, NONCE, n_a)
    (n_b,) = recv_msg(sock, OPEN, 1)
    if len(n_b) != 32 or not hmac.compare_digest(commitment, mac(n_b, b"commit", pk_b, pk_a)):
        raise SecureError("commitment mismatch")
    transcript = pack(LABEL, pc_id.encode(), phone_id, pk_a, pk_b, n_a, n_b)
    digest = hashlib.sha256(b"code" + transcript).digest()
    code = f"{int.from_bytes(digest[:4], 'big') % 1_000_000:06d}"
    paired = hkdf(shared(key, pk_b), n_a + n_b, b"pair" + transcript, 32)
    name = phone_name.decode("utf-8", "replace")
    if not confirm(code, name):
        send_msg(sock, REJECT)
        raise Denied("rejected")
    send_msg(sock, CONFIRM, mac(paired, b"confirm pc"))
    (proof,) = recv_msg(sock, CONFIRM, 1)
    if not hmac.compare_digest(proof, mac(paired, b"confirm phone")):
        raise SecureError("confirmation mismatch")
    return phone_id.decode("utf-8", "replace"), name, paired


def connect(sock, pc_id, paired):
    """Authenticate with a paired phone and return a Session."""
    key = new_key()
    nonce_a, pk_a = os.urandom(32), public_bytes(key)
    send_msg(sock, HELLO, pc_id.encode(), nonce_a, pk_a)
    nonce_b, pk_b, proof = recv_msg(sock, HELLO_OK, 3)
    transcript = pack(LABEL, pc_id.encode(), nonce_a, pk_a, nonce_b, pk_b)
    if not hmac.compare_digest(proof, mac(paired, b"phone", transcript)):
        raise SecureError("phone could not prove it is paired")
    send_msg(sock, FINISH, mac(paired, b"pc", transcript))
    keys = hkdf(shared(key, pk_b), paired, b"session" + transcript, 128)
    return Session(sock, send=keys[0:32], recv=keys[32:64], udp_send=keys[64:96], udp_recv=keys[96:128])


class Session:
    """Encrypted records over TCP, plus keys for UDP packets."""

    def __init__(self, sock, send, recv, udp_send, udp_recv):
        self.sock = sock
        self._send, self._recv = AESGCM(send), AESGCM(recv)
        self._udp_send, self._udp_recv = AESGCM(udp_send), AESGCM(udp_recv)
        self._out = self._in = self._udp_out = 0
        self._lock = threading.Lock()

    def send(self, data):
        with self._lock:
            sealed = self._send.encrypt(struct.pack(">4xQ", self._out), data, None)
            self._out += 1
            self.sock.sendall(struct.pack(">I", len(sealed)) + sealed)

    def recv(self):
        (length,) = struct.unpack(">I", read_exact(self.sock, 4))
        if not 16 <= length <= MAX_RECORD:
            raise SecureError("bad record length")
        sealed = read_exact(self.sock, length)
        try:
            data = self._recv.decrypt(struct.pack(">4xQ", self._in), sealed, None)
        except InvalidTag as e:
            raise SecureError("record failed authentication") from e
        self._in += 1
        return data

    def ping(self):
        """UDP packet that tells the phone where to send audio."""
        self._udp_out += 1
        header = b"NMP2" + struct.pack(">I", self._udp_out)
        return header + self._udp_send.encrypt(struct.pack(">8xI", self._udp_out), b"", header)

    def open_audio(self, packet):
        """(sequence, flags, pcm) for a genuine audio packet, otherwise None."""
        if len(packet) < 25 or packet[:4] != b"NMA2":
            return None
        header = packet[:9]
        seq, flags = struct.unpack_from(">IB", packet, 4)
        try:
            return seq, flags, self._udp_recv.decrypt(struct.pack(">8xI", seq), packet[9:], header)
        except InvalidTag:
            return None

    def close(self):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
