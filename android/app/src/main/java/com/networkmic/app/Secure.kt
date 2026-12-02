package com.networkmic.app

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Phone half of pairing and encryption. The messages and the reasons for them are described
 * at the top of desktop/src/secure.rs. Plain JVM code, so it can be tested without a phone.
 */
object Secure {
    const val PAIR = 1
    const val COMMIT = 2
    const val NONCE = 3
    const val OPEN = 4
    const val CONFIRM = 5
    const val REJECT = 6
    const val HELLO = 10
    const val HELLO_OK = 11
    const val FINISH = 12
    const val DENY = 13
    private const val MAX_HANDSHAKE = 2048
    private val LABEL = "NMIC2".toByteArray()
    private val random = SecureRandom()

    class Failed(message: String) : IOException(message)
    class Message(val kind: Int, val fields: List<ByteArray>)
    class Paired(val pcId: String, val name: String, val key: ByteArray)

    // ---------- primitives ----------

    fun pack(vararg fields: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (f in fields) {
            require(f.size <= 0xFFFF)
            out.write(f.size ushr 8)
            out.write(f.size)
            out.write(f)
        }
        return out.toByteArray()
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    fun mac(key: ByteArray, vararg parts: ByteArray) = hmac(key, pack(*parts))

    fun hkdf(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmac(salt, secret)
        var out = ByteArray(0)
        var block = ByteArray(0)
        var i = 1
        while (out.size < length) {
            block = hmac(prk, block + info + byteArrayOf(i.toByte()))
            out += block
            i++
        }
        return out.copyOf(length)
    }

    fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    private val curve: ECParameterSpec = AlgorithmParameters.getInstance("EC").run {
        init(ECGenParameterSpec("secp256r1"))
        getParameterSpec(ECParameterSpec::class.java)
    }

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"), random)
        generateKeyPair()
    }

    private fun fixed(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        val n = minOf(32, raw.size)
        raw.copyInto(out, 32 - n, raw.size - n)
        return out
    }

    private fun publicBytes(pair: KeyPair): ByteArray {
        val w = (pair.public as ECPublicKey).w
        return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY)
    }

    private fun shared(pair: KeyPair, peer: ByteArray): ByteArray {
        if (peer.size != 65 || peer[0].toInt() != 4) throw Failed("bad public key")
        val x = BigInteger(1, peer.copyOfRange(1, 33))
        val y = BigInteger(1, peer.copyOfRange(33, 65))
        val p = (curve.curve.field as ECFieldFp).p
        // A point off the curve could leak the private key, so do not rely on the provider to check.
        val right = (x.pow(3) + curve.curve.a * x + curve.curve.b).mod(p)
        if (x >= p || y >= p || (y * y).mod(p) != right) throw Failed("bad public key")
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve))
        return KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(key, true)
            generateSecret()
        }
    }

    private fun same(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)

    // ---------- handshake framing ----------

    fun send(out: OutputStream, kind: Int, vararg fields: ByteArray) {
        val body = byteArrayOf(kind.toByte()) + pack(*fields)
        out.write(ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array())
        out.flush()
    }

    fun read(input: InputStream): Message {
        val data = DataInputStream(input)
        val length = data.readInt()
        if (length !in 1..MAX_HANDSHAKE) throw Failed("bad message length")
        val body = ByteArray(length).also { data.readFully(it) }
        val fields = ArrayList<ByteArray>()
        var i = 1
        while (i < length) {
            if (i + 2 > length) throw Failed("truncated message")
            val n = ((body[i].toInt() and 0xFF) shl 8) or (body[i + 1].toInt() and 0xFF)
            if (i + 2 + n > length) throw Failed("truncated message")
            fields += body.copyOfRange(i + 2, i + 2 + n)
            i += 2 + n
        }
        return Message(body[0].toInt(), fields)
    }

    private fun expect(input: InputStream, kind: Int, count: Int): List<ByteArray> {
        val m = read(input)
        if (m.kind == REJECT) throw Failed("rejected on the PC")
        if (m.kind != kind || m.fields.size != count) throw Failed("unexpected message")
        return m.fields
    }

    fun deny(out: OutputStream, reason: String) = send(out, DENY, reason.toByteArray())

    // ---------- pairing and session ----------

    /** Answers a PAIR message. [confirm] shows the code and waits for the user on this phone. */
    fun pair(
        first: Message, input: InputStream, out: OutputStream,
        phoneId: String, phoneName: String, confirm: (code: String, pcName: String) -> Boolean,
    ): Paired {
        if (first.kind != PAIR || first.fields.size != 3) throw Failed("unexpected message")
        val (pcId, pcName, pkA) = first.fields
        if (!String(pcId).matches(Regex("[0-9A-Za-z]{1,64}"))) throw Failed("bad PC id")
        val keys = newKey()
        val pkB = publicBytes(keys)
        val nB = randomBytes(32)
        send(out, COMMIT, phoneId.toByteArray(), phoneName.toByteArray(), pkB,
            mac(nB, "commit".toByteArray(), pkB, pkA))
        val nA = expect(input, NONCE, 1)[0]
        if (nA.size != 32) throw Failed("bad nonce")
        send(out, OPEN, nB)
        val transcript = pack(LABEL, pcId, phoneId.toByteArray(), pkA, pkB, nA, nB)
        val digest = MessageDigest.getInstance("SHA-256").digest("code".toByteArray() + transcript)
        val number = (ByteBuffer.wrap(digest).int.toLong() and 0xFFFFFFFFL) % 1_000_000
        val code = number.toString().padStart(6, '0')
        val paired = hkdf(shared(keys, pkA), nA + nB, "pair".toByteArray() + transcript, 32)
        val name = String(pcName)
        if (!confirm(code, name)) {
            send(out, REJECT)
            throw Failed("rejected on the phone")
        }
        send(out, CONFIRM, mac(paired, "confirm phone".toByteArray()))
        if (!same(expect(input, CONFIRM, 1)[0], mac(paired, "confirm pc".toByteArray())))
            throw Failed("confirmation mismatch")
        return Paired(String(pcId), name, paired)
    }

    /** Answers a HELLO from a PC whose pairing key is [paired]. */
    fun accept(first: Message, input: InputStream, out: OutputStream, paired: ByteArray): Session {
        if (first.kind != HELLO || first.fields.size != 3) throw Failed("unexpected message")
        val (pcId, nonceA, pkA) = first.fields
        val keys = newKey()
        val pkB = publicBytes(keys)
        val nonceB = randomBytes(32)
        val transcript = pack(LABEL, pcId, nonceA, pkA, nonceB, pkB)
        send(out, HELLO_OK, nonceB, pkB, mac(paired, "phone".toByteArray(), transcript))
        if (!same(expect(input, FINISH, 1)[0], mac(paired, "pc".toByteArray(), transcript)))
            throw Failed("PC could not prove it is paired")
        val k = hkdf(shared(keys, pkA), paired, "session".toByteArray() + transcript, 128)
        fun part(i: Int) = SecretKeySpec(k, i * 32, 32, "AES")
        return Session(input, out, recvKey = part(0), sendKey = part(1), udpRecvKey = part(2), udpSendKey = part(3))
    }

    /** Encrypted records over TCP, plus keys for UDP packets. */
    class Session(
        private val input: InputStream,
        private val out: OutputStream,
        private val recvKey: SecretKeySpec,
        private val sendKey: SecretKeySpec,
        private val udpRecvKey: SecretKeySpec,
        private val udpSendKey: SecretKeySpec,
    ) {
        private var outCount = 0L
        private var inCount = 0L
        private var lastPing = 0L

        private fun cipher(mode: Int, key: SecretKeySpec, counter: Long): Cipher =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(counter).array()))
            }

        @Synchronized
        fun send(data: ByteArray) {
            val sealed = cipher(Cipher.ENCRYPT_MODE, sendKey, outCount++).doFinal(data)
            out.write(ByteBuffer.allocate(4 + sealed.size).putInt(sealed.size).put(sealed).array())
            out.flush()
        }

        fun recv(): ByteArray {
            val data = DataInputStream(input)
            val length = data.readInt()
            if (length !in 16..65536) throw Failed("bad record length")
            val sealed = ByteArray(length).also { data.readFully(it) }
            try {
                return cipher(Cipher.DECRYPT_MODE, recvKey, inCount++).doFinal(sealed)
            } catch (e: GeneralSecurityException) {
                throw Failed("record failed authentication")
            }
        }

        /** True for a genuine, new ping from the PC. Replayed or forged packets are refused. */
        fun isPing(packet: ByteArray, length: Int): Boolean {
            if (length != 24 || String(packet, 0, 4, Charsets.ISO_8859_1) != "NMP2") return false
            val seq = ByteBuffer.wrap(packet, 4, 4).int.toLong() and 0xFFFFFFFFL
            if (seq <= lastPing) return false
            return try {
                cipher(Cipher.DECRYPT_MODE, udpRecvKey, seq).run {
                    updateAAD(packet, 0, 8)
                    doFinal(packet, 8, 16)
                }
                lastPing = seq
                true
            } catch (e: GeneralSecurityException) {
                false
            }
        }

        /** Seals one audio packet into [packet] and returns its length. */
        fun sealAudio(seq: Int, flags: Int, pcm: ByteArray, length: Int, packet: ByteArray): Int {
            ByteBuffer.wrap(packet).put("NMA2".toByteArray()).putInt(seq).put(flags.toByte())
            return 9 + cipher(Cipher.ENCRYPT_MODE, udpSendKey, seq.toLong() and 0xFFFFFFFFL).run {
                updateAAD(packet, 0, 9)
                doFinal(pcm, 0, length, packet, 9)
            }
        }
    }
}
