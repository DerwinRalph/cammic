package com.networkmic.app

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The real phone-side security code on a local port, for pc/tests/test_secure.py to attack.
 * Skipped in an ordinary test run; it needs NM_SECURE_PORT and NM_CODE_FILE.
 */
class SecurePhone {
    private val keys = HashMap<String, ByteArray>()

    @Test
    fun serve() {
        val port = System.getenv("NM_SECURE_PORT")?.toInt()
        assumeTrue(port != null)
        val udp = DatagramSocket(port!!, InetAddress.getLoopbackAddress())
        udp.soTimeout = 3000
        ServerSocket(port, 10, InetAddress.getLoopbackAddress()).use { server ->
            while (true) {
                val stop = server.accept().use { s ->
                    s.soTimeout = 4000
                    try {
                        handle(s, udp)
                    } catch (e: Exception) {
                        println("phone: $e")
                        false
                    }
                }
                if (stop) return
            }
        }
    }

    /** True when the tests are finished. */
    private fun handle(s: Socket, udp: DatagramSocket): Boolean {
        val input = s.getInputStream()
        val out = s.getOutputStream()
        val first = Secure.read(input)
        when (first.kind) {
            99 -> return true
            Secure.PAIR -> {
                val p = Secure.pair(first, input, out, "phone1", "Test Phone") { code, name ->
                    File(System.getenv("NM_CODE_FILE")!!).writeText(code)
                    name != "deny me"
                }
                keys[p.pcId] = p.key
            }
            Secure.HELLO -> {
                val key = keys[String(first.fields[0])]
                if (key == null) Secure.deny(out, "unpaired")
                else talk(Secure.accept(first, input, out, key), udp)
            }
        }
        return false
    }

    private fun talk(session: Secure.Session, udp: DatagramSocket) {
        session.send("welcome".toByteArray())
        while (true) {
            when (val m = String(session.recv())) {
                "bye" -> return
                "big" -> session.send(ByteArray(3_000_000) { (it * 7).toByte() })
                "ping" -> {
                    val d = DatagramPacket(ByteArray(64), 64)
                    udp.receive(d)
                    val ok = session.isPing(d.data, d.length)
                    session.send("ping $ok".toByteArray())
                    if (ok) {
                        val packet = ByteArray(2000)
                        val n = session.sealAudio(41, 1, "hello pcm".toByteArray(), 9, packet)
                        udp.send(DatagramPacket(packet, n, d.socketAddress))
                    }
                }
                else -> session.send("echo $m".toByteArray())
            }
        }
    }
}
