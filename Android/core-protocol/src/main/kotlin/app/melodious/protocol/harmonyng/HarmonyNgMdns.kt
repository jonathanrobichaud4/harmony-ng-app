package app.melodious.protocol.harmonyng

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException

/**
 * A small mDNS browser for Harmony-NG hubs, which announce `_harmony-ng._tcp.local.` on port
 * 8089 with the TXT keys `id`, `ver`, `api`, `auth` and `name` (harmony-ng docs/API.md 1.11).
 * Plain JVM sockets, so it runs in tests too; Android also needs a multicast lock, which the
 * app holds while it scans.
 */
object HarmonyNgMdns {
    const val SERVICE = "_harmony-ng._tcp.local"
    private const val MDNS_ADDRESS = "224.0.0.251"
    private const val MDNS_PORT = 5353

    data class Hub(
        val host: String,
        val port: Int,
        val hubId: String,
        val name: String,
        val version: String,
        val authEnabled: Boolean,
    )

    /** Sends one PTR query and collects the answers for [timeoutMs]. */
    fun browse(timeoutMs: Int = 1800): List<Hub> {
        val found = LinkedHashMap<String, Hub>()
        try {
            MulticastSocket(null as java.net.SocketAddress?).use { socket ->
                socket.reuseAddress = true
                socket.bind(java.net.InetSocketAddress(0))
                socket.soTimeout = 300
                socket.timeToLive = 255
                val query = buildQuery(SERVICE)
                val group = InetAddress.getByName(MDNS_ADDRESS)
                socket.send(DatagramPacket(query, query.size, group, MDNS_PORT))
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(9000)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val sender = packet.address?.hostAddress
                        for (hub in parseResponse(buf.copyOf(packet.length), sender)) {
                            found[hub.hubId.ifBlank { hub.host }] = hub
                        }
                    } catch (_: SocketTimeoutException) {
                        // keep listening until the deadline
                    }
                }
            }
        } catch (_: Exception) {
            // No multicast on this network: other discovery paths still run.
        }
        return found.values.toList()
    }

    /** A standard query for PTR [service], asking for a unicast answer (QU bit). */
    fun buildQuery(service: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        writeName(out, service)
        out.write(byteArrayOf(0, 12, 0x80.toByte(), 1)) // PTR, QU + IN
        return out.toByteArray()
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (label in name.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }

    private class Reader(val data: ByteArray) {
        fun u8(at: Int) = data[at].toInt() and 0xff
        fun u16(at: Int) = (u8(at) shl 8) or u8(at + 1)

        /** Reads a (possibly compressed) name at [start]; returns it and the offset after it. */
        fun name(start: Int): Pair<String, Int> {
            val labels = mutableListOf<String>()
            var pos = start
            var end = -1
            var jumps = 0
            while (true) {
                val len = u8(pos)
                when {
                    len == 0 -> { if (end < 0) end = pos + 1; break }
                    (len and 0xC0) == 0xC0 -> {
                        if (end < 0) end = pos + 2
                        pos = ((len and 0x3F) shl 8) or u8(pos + 1)
                        if (++jumps > 32) break
                    }
                    else -> {
                        labels += String(data, pos + 1, len, Charsets.UTF_8)
                        pos += len + 1
                    }
                }
            }
            return labels.joinToString(".") to end
        }
    }

    /**
     * The Harmony-NG hubs in one mDNS response: each SRV under [SERVICE] with its port, the A
     * record of its target (else the sender's address) and its TXT keys.
     */
    fun parseResponse(data: ByteArray, sender: String?): List<Hub> {
        if (data.size < 12) return emptyList()
        val r = Reader(data)
        return try {
            val qd = r.u16(4)
            val count = r.u16(6) + r.u16(8) + r.u16(10)
            var pos = 12
            repeat(qd) { pos = r.name(pos).second + 4 }
            val srv = HashMap<String, Pair<String, Int>>()
            val txt = HashMap<String, Map<String, String>>()
            val a = HashMap<String, String>()
            repeat(count) {
                val (name, after) = r.name(pos)
                val type = r.u16(after)
                val len = r.u16(after + 8)
                val rdata = after + 10
                when (type) {
                    33 -> srv[name.lowercase()] = r.name(rdata + 6).first.lowercase() to r.u16(rdata + 4)
                    16 -> {
                        val map = LinkedHashMap<String, String>()
                        var p = rdata
                        while (p < rdata + len) {
                            val l = r.u8(p)
                            val entry = String(data, p + 1, l, Charsets.UTF_8)
                            val eq = entry.indexOf('=')
                            if (eq > 0) map[entry.substring(0, eq)] = entry.substring(eq + 1)
                            p += l + 1
                        }
                        txt[name.lowercase()] = map
                    }
                    1 -> if (len == 4) a[name.lowercase()] =
                        (0 until 4).joinToString(".") { r.u8(rdata + it).toString() }
                }
                pos = rdata + len
            }
            srv.filterKeys { it.endsWith(SERVICE) }.mapNotNull { (instance, target) ->
                val host = a[target.first] ?: sender ?: return@mapNotNull null
                val t = txt[instance].orEmpty()
                Hub(
                    host = host,
                    port = target.second,
                    hubId = t["id"].orEmpty(),
                    name = t["name"]?.takeIf { it.isNotBlank() } ?: instance.removeSuffix(".$SERVICE"),
                    version = t["ver"].orEmpty(),
                    authEnabled = t["auth"] == "1",
                )
            }
        } catch (_: IndexOutOfBoundsException) {
            emptyList()
        }
    }
}
