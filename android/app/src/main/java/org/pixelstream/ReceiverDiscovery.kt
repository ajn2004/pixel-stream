package org.pixelstream

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.HttpURLConnection
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

data class Receiver(
    val id: String,
    val name: String,
    val host: String,
    val controlPort: Int = 8767,
    val resolution: String = "Unknown",
    val available: Boolean = true
) {
    fun toJson() = JSONObject()
        .put("id", id).put("name", name).put("host", host)
        .put("controlPort", controlPort).put("resolution", resolution)
        .put("available", available)

    companion object {
        fun fromJson(json: JSONObject) = Receiver(
            json.getString("id"), json.getString("name"), json.getString("host"),
            json.optInt("controlPort", 8767), json.optString("resolution", "Unknown"),
            json.optBoolean("available", true)
        )
    }
}

/** Roku SSDP discovery and bounded, read-only ECP device-info lookup. */
object ReceiverDiscovery {
    private const val MULTICAST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val RESPONSE_WINDOW_MS = 1800
    private const val MAX_DATAGRAM = 4096

    fun discover(): List<Receiver> {
        val request = ("M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $MULTICAST:$SSDP_PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: roku:ecp\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)
        val results = linkedMapOf<String, Receiver>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 250
            socket.send(DatagramPacket(request, request.size,
                InetSocketAddress(MULTICAST, SSDP_PORT)))
            val deadline = System.nanoTime() + RESPONSE_WINDOW_MS * 1_000_000L
            val bytes = ByteArray(MAX_DATAGRAM)
            while (System.nanoTime() < deadline) {
                try {
                    val packet = DatagramPacket(bytes, bytes.size)
                    socket.receive(packet)
                    val headers = parseHeaders(String(packet.data, packet.offset, packet.length, Charsets.US_ASCII))
                    val location = headers["location"] ?: continue
                    val advertisedId = headers["usn"]?.substringAfter("uuid:roku:ecp:", "")?.trim()
                    val host = try { URL(location).host } catch (_: Exception) { continue }
                    if (host.isBlank() || host.length > 253) continue
                    val info = deviceInfo(host)
                    val id = advertisedId?.takeIf { it.isNotBlank() && it.length <= 128 }
                        ?: info?.first ?: host
                    val receiver = Receiver(id, info?.second ?: "Roku", host,
                        resolution = info?.third ?: "Unknown")
                    results[id] = receiver.copy(available = ReceiverControl.probe(receiver))
                } catch (_: SocketTimeoutException) {
                    // Recheck the monotonic deadline; the receive loop is intentionally bounded.
                }
            }
        }
        return results.values.toList()
    }

    private fun parseHeaders(response: String): Map<String, String> =
        response.lineSequence().mapNotNull { line ->
            val split = line.indexOf(':')
            if (split <= 0) null else line.substring(0, split).trim().lowercase(Locale.ROOT) to
                line.substring(split + 1).trim()
        }.toMap()

    private fun deviceInfo(host: String): Triple<String?, String?, String?>? {
        val connection = try {
            (URL("http://$host:8060/query/device-info").openConnection() as HttpURLConnection).apply {
                connectTimeout = 700
                readTimeout = 700
                requestMethod = "GET"
            }
        } catch (_: Exception) { return null }
        return try {
            if (connection.responseCode != 200) return null
            val body = connection.inputStream.bufferedReader().use { it.readText().take(16_384) }
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setXIncludeAware(false)
                isExpandEntityReferences = false
            }
            val root = factory.newDocumentBuilder().parse(body.byteInputStream()).documentElement
            fun tag(name: String): String? = root.getElementsByTagName(name).item(0)?.textContent
                ?.trim()?.takeIf { it.isNotEmpty() && it.length <= 256 }
            Triple(tag("serial-number") ?: tag("udn"), tag("user-device-name") ?: tag("model-name"),
                tag("ui-resolution"))
        } catch (_: Exception) { null } finally {
            connection.disconnect()
        }
    }
}
