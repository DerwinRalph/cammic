//! Pairing and encryption, byte for byte the same as pc/secure.py and the phone's Secure.kt.
//!
//! Every handshake message is: u32 length, type byte, then fields, each u16 length + bytes.
//! Pairing: PAIR -> COMMIT -> NONCE -> OPEN, both show a 6-digit code, then CONFIRM both ways.
//! Session: HELLO -> HELLO_OK -> FINISH, then AES-256-GCM records over TCP and sealed UDP packets.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use hmac::{Hmac, Mac};
use p256::ecdh::EphemeralSecret;
use p256::PublicKey;
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};
use std::fmt;
use std::io::{self, Read, Write};
use std::net::{Shutdown, TcpStream};
use std::sync::Mutex;

pub const PAIR: u8 = 1;
pub const COMMIT: u8 = 2;
pub const NONCE: u8 = 3;
pub const OPEN: u8 = 4;
pub const CONFIRM: u8 = 5;
pub const REJECT: u8 = 6;
pub const HELLO: u8 = 10;
pub const HELLO_OK: u8 = 11;
pub const FINISH: u8 = 12;
pub const DENY: u8 = 13;
const MAX_HANDSHAKE: usize = 2048;
const MAX_RECORD: usize = 8 * 1024 * 1024;
const LABEL: &[u8] = b"NMIC2";

#[derive(Debug)]
pub enum Error {
    Io(io::Error),
    /// The phone refused: "unpaired", "busy" or "rejected".
    Denied(String),
    Bad(&'static str),
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Io(e) => write!(f, "{e}"),
            Error::Denied(r) => write!(f, "{r}"),
            Error::Bad(m) => write!(f, "{m}"),
        }
    }
}

impl From<io::Error> for Error {
    fn from(e: io::Error) -> Self {
        if e.kind() == io::ErrorKind::UnexpectedEof {
            Error::Bad("connection closed")
        } else {
            Error::Io(e)
        }
    }
}

pub type Result<T> = std::result::Result<T, Error>;

// ---------- primitives ----------

pub fn pack(fields: &[&[u8]]) -> Vec<u8> {
    let mut out = Vec::new();
    for f in fields {
        out.extend_from_slice(&(f.len() as u16).to_be_bytes());
        out.extend_from_slice(f);
    }
    out
}

fn hmac256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut m = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("any key length");
    m.update(data);
    m.finalize().into_bytes().into()
}

pub fn mac(key: &[u8], parts: &[&[u8]]) -> [u8; 32] {
    hmac256(key, &pack(parts))
}

pub fn hkdf(secret: &[u8], salt: &[u8], info: &[u8], length: usize) -> Vec<u8> {
    let prk = hmac256(salt, secret);
    let mut out = Vec::new();
    let mut block: Vec<u8> = Vec::new();
    let mut i = 1u8;
    while out.len() < length {
        let mut input = block.clone();
        input.extend_from_slice(info);
        input.push(i);
        block = hmac256(&prk, &input).to_vec();
        out.extend_from_slice(&block);
        i += 1;
    }
    out.truncate(length);
    out
}

/// Constant-time comparison.
fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

fn random32() -> [u8; 32] {
    let mut b = [0u8; 32];
    OsRng.fill_bytes(&mut b);
    b
}

struct KeyPair {
    secret: EphemeralSecret,
    public: Vec<u8>,
}

fn new_key() -> KeyPair {
    let secret = EphemeralSecret::random(&mut OsRng);
    let public = secret.public_key().to_sec1_bytes().to_vec(); // uncompressed point, 65 bytes
    KeyPair { secret, public }
}

fn shared(key: &KeyPair, peer: &[u8]) -> Result<Vec<u8>> {
    let point = PublicKey::from_sec1_bytes(peer).map_err(|_| Error::Bad("bad public key"))?;
    Ok(key.secret.diffie_hellman(&point).raw_secret_bytes().to_vec())
}

// ---------- handshake framing ----------

fn send_msg(s: &mut TcpStream, kind: u8, fields: &[&[u8]]) -> Result<()> {
    let mut body = vec![kind];
    body.extend_from_slice(&pack(fields));
    let mut out = (body.len() as u32).to_be_bytes().to_vec();
    out.extend_from_slice(&body);
    s.write_all(&out)?;
    Ok(())
}

fn recv_msg(s: &mut TcpStream, expected: u8, count: usize) -> Result<Vec<Vec<u8>>> {
    let mut len = [0u8; 4];
    s.read_exact(&mut len)?;
    let length = u32::from_be_bytes(len) as usize;
    if !(1..=MAX_HANDSHAKE).contains(&length) {
        return Err(Error::Bad("bad message length"));
    }
    let mut body = vec![0u8; length];
    s.read_exact(&mut body)?;
    let mut fields = Vec::new();
    let mut i = 1;
    while i < length {
        if i + 2 > length {
            return Err(Error::Bad("truncated message"));
        }
        let n = u16::from_be_bytes([body[i], body[i + 1]]) as usize;
        if i + 2 + n > length {
            return Err(Error::Bad("truncated message"));
        }
        fields.push(body[i + 2..i + 2 + n].to_vec());
        i += 2 + n;
    }
    if body[0] == DENY {
        let reason = fields.first().map(|f| String::from_utf8_lossy(f).into_owned()).unwrap_or_else(|| "denied".into());
        return Err(Error::Denied(reason));
    }
    if body[0] == REJECT {
        return Err(Error::Denied("rejected".into()));
    }
    if body[0] != expected || fields.len() != count {
        return Err(Error::Bad("unexpected message"));
    }
    Ok(fields)
}

// ---------- pairing and session ----------

pub struct Paired {
    pub phone_id: String,
    pub name: String,
    pub key: Vec<u8>,
}

/// Pairs with the phone. `confirm(code, phone_name)` asks the user.
pub fn pair(s: &mut TcpStream, pc_id: &str, pc_name: &str, confirm: impl FnOnce(&str, &str) -> bool) -> Result<Paired> {
    let key = new_key();
    let pk_a = key.public.clone();
    send_msg(s, PAIR, &[pc_id.as_bytes(), pc_name.as_bytes(), &pk_a])?;
    let f = recv_msg(s, COMMIT, 4)?;
    let (phone_id, phone_name, pk_b, commitment) = (&f[0], &f[1], &f[2], &f[3]);
    let n_a = random32();
    send_msg(s, NONCE, &[&n_a])?;
    let n_b = recv_msg(s, OPEN, 1)?.remove(0);
    if n_b.len() != 32 || !same(commitment, &mac(&n_b, &[b"commit", pk_b, &pk_a])) {
        return Err(Error::Bad("commitment mismatch"));
    }
    let transcript = pack(&[LABEL, pc_id.as_bytes(), phone_id, &pk_a, pk_b, &n_a, &n_b]);
    let digest = Sha256::digest([b"code".as_slice(), &transcript].concat());
    let code = format!("{:06}", u32::from_be_bytes([digest[0], digest[1], digest[2], digest[3]]) % 1_000_000);
    let salt = [n_a.as_slice(), &n_b].concat();
    let paired = hkdf(&shared(&key, pk_b)?, &salt, &[b"pair".as_slice(), &transcript].concat(), 32);
    let name = String::from_utf8_lossy(phone_name).into_owned();
    if !confirm(&code, &name) {
        send_msg(s, REJECT, &[])?;
        return Err(Error::Denied("rejected".into()));
    }
    send_msg(s, CONFIRM, &[&mac(&paired, &[b"confirm pc"])])?;
    let proof = recv_msg(s, CONFIRM, 1)?.remove(0);
    if !same(&proof, &mac(&paired, &[b"confirm phone"])) {
        return Err(Error::Bad("confirmation mismatch"));
    }
    Ok(Paired { phone_id: String::from_utf8_lossy(phone_id).into_owned(), name, key: paired })
}

/// Authenticates with a paired phone.
pub fn connect(mut s: TcpStream, pc_id: &str, paired: &[u8]) -> Result<Session> {
    let key = new_key();
    let nonce_a = random32();
    let pk_a = key.public.clone();
    send_msg(&mut s, HELLO, &[pc_id.as_bytes(), &nonce_a, &pk_a])?;
    let f = recv_msg(&mut s, HELLO_OK, 3)?;
    let (nonce_b, pk_b, proof) = (&f[0], &f[1], &f[2]);
    let transcript = pack(&[LABEL, pc_id.as_bytes(), &nonce_a, &pk_a, nonce_b, pk_b]);
    if !same(proof, &mac(paired, &[b"phone", &transcript])) {
        return Err(Error::Bad("phone could not prove it is paired"));
    }
    send_msg(&mut s, FINISH, &[&mac(paired, &[b"pc", &transcript])])?;
    let keys = hkdf(&shared(&key, pk_b)?, paired, &[b"session".as_slice(), &transcript].concat(), 128);
    let cipher = |k: &[u8]| Aes256Gcm::new_from_slice(k).expect("32 bytes");
    let reader = s.try_clone()?;
    Ok(Session {
        write: Mutex::new((s.try_clone()?, cipher(&keys[0..32]), 0)),
        read: Mutex::new((reader, cipher(&keys[32..64]), 0)),
        udp_send: Mutex::new((cipher(&keys[64..96]), 0)),
        udp_recv: cipher(&keys[96..128]),
        stream: s,
    })
}

fn record_nonce(n: u64) -> [u8; 12] {
    let mut b = [0u8; 12];
    b[4..].copy_from_slice(&n.to_be_bytes());
    b
}

fn udp_nonce(n: u32) -> [u8; 12] {
    let mut b = [0u8; 12];
    b[8..].copy_from_slice(&n.to_be_bytes());
    b
}

/// Encrypted records over TCP, plus keys for UDP packets. Sending and receiving may happen on
/// different threads.
pub struct Session {
    write: Mutex<(TcpStream, Aes256Gcm, u64)>,
    read: Mutex<(TcpStream, Aes256Gcm, u64)>,
    udp_send: Mutex<(Aes256Gcm, u32)>,
    udp_recv: Aes256Gcm,
    stream: TcpStream,
}

impl Session {
    pub fn send(&self, data: &[u8]) -> Result<()> {
        let mut w = self.write.lock().unwrap();
        let (stream, cipher, counter) = &mut *w;
        let sealed = cipher.encrypt(&Nonce::from(record_nonce(*counter)), data).map_err(|_| Error::Bad("encrypt"))?;
        *counter += 1;
        let mut out = (sealed.len() as u32).to_be_bytes().to_vec();
        out.extend_from_slice(&sealed);
        stream.write_all(&out)?;
        Ok(())
    }

    pub fn recv(&self) -> Result<Vec<u8>> {
        let mut r = self.read.lock().unwrap();
        let (stream, cipher, counter) = &mut *r;
        let mut len = [0u8; 4];
        stream.read_exact(&mut len)?;
        let length = u32::from_be_bytes(len) as usize;
        if !(16..=MAX_RECORD).contains(&length) {
            return Err(Error::Bad("bad record length"));
        }
        let mut sealed = vec![0u8; length];
        stream.read_exact(&mut sealed)?;
        let data = cipher
            .decrypt(&Nonce::from(record_nonce(*counter)), sealed.as_slice())
            .map_err(|_| Error::Bad("record failed authentication"))?;
        *counter += 1;
        Ok(data)
    }

    pub fn set_read_timeout(&self, d: std::time::Duration) {
        let _ = self.stream.set_read_timeout(Some(d));
    }

    /// The UDP packet that tells the phone where to send audio.
    pub fn ping(&self) -> Vec<u8> {
        let mut u = self.udp_send.lock().unwrap();
        u.1 += 1;
        let n = u.1;
        let mut header = b"NMP2".to_vec();
        header.extend_from_slice(&n.to_be_bytes());
        let tag = u.0.encrypt(&Nonce::from(udp_nonce(n)), Payload { msg: b"", aad: &header }).unwrap_or_default();
        header.extend_from_slice(&tag);
        header
    }

    /// (sequence, flags, pcm) for a genuine audio packet.
    pub fn open_audio(&self, packet: &[u8]) -> Option<(u32, u8, Vec<u8>)> {
        if packet.len() < 25 || &packet[..4] != b"NMA2" {
            return None;
        }
        let seq = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
        let flags = packet[8];
        let pcm = self
            .udp_recv
            .decrypt(&Nonce::from(udp_nonce(seq)), Payload { msg: &packet[9..], aad: &packet[..9] })
            .ok()?;
        Some((seq, flags, pcm))
    }

    pub fn close(&self) {
        let _ = self.stream.shutdown(Shutdown::Both);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hkdf_matches_rfc5869_case_1() {
        let ikm = [0x0bu8; 22];
        let salt: Vec<u8> = (0u8..=0x0c).collect();
        let info: Vec<u8> = (0xf0u8..=0xf9).collect();
        let okm = hkdf(&ikm, &salt, &info, 42);
        let hex: String = okm.iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(hex, "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
    }

    #[test]
    fn pack_is_length_prefixed() {
        assert_eq!(pack(&[b"ab", b""]), vec![0, 2, b'a', b'b', 0, 0]);
    }
}
