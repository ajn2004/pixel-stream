package org.pixelstream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.json.JSONObject
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ReceiverControlTest {
    @Test fun probeRecognizesPixelStreamReadyHandshake() {
        val server = ServerSocket(0)
        val peer = Thread {
            server.accept().use { socket ->
                socket.getInputStream().bufferedReader().readLine()
                socket.getOutputStream().write(
                    "{\"v\":1,\"type\":\"READY\",\"service\":\"pixelstream\"}\n".toByteArray()
                )
                socket.getOutputStream().flush()
            }
            server.close()
        }
        peer.start()
        assertTrue(ReceiverControl.probe(Receiver("test", "test", "127.0.0.1", server.localPort)))
        peer.join(1000)
    }

    @Test fun probeRejectsAListenerThatIsNotPixelStream() {
        val server = ServerSocket(0)
        val peer = Thread {
            server.accept().use { socket ->
                socket.getInputStream().bufferedReader().readLine()
                socket.getOutputStream().write(
                    "{\"v\":1,\"type\":\"READY\",\"service\":\"other\"}\n".toByteArray()
                )
                socket.getOutputStream().flush()
            }
            server.close()
        }
        peer.start()
        assertFalse(ReceiverControl.probe(Receiver("test", "test", "127.0.0.1", server.localPort)))
        peer.join(1000)
    }

    @Test fun clientWaitsForApprovalThenHandsOffTheFreshStreamAndReceivesStop() {
        val server = ServerSocket(0)
        server.soTimeout = 5000
        val serverFailure = AtomicReference<Throwable?>()
        val streamUrl = "http://192.168.1.42:8766/frame.jpg?token=" + "a".repeat(48)
        val peer = Thread {
            try {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream()
                    val hello = JSONObject(input.readLine())
                    assertEquals("HELLO", hello.getString("type"))
                    assertFalse(hello.getBoolean("probe"))
                    output.write("{\"v\":1,\"type\":\"READY\",\"service\":\"pixelstream\"}\n".toByteArray())
                    output.flush()
                    val connect = JSONObject(input.readLine())
                    assertEquals("CONNECT", connect.getString("type"))
                    val session = connect.getString("session")
                    output.write(JSONObject().put("v", 1).put("type", "APPROVED")
                        .put("session", session).toString().plus("\n").toByteArray())
                    output.flush()
                    val stream = JSONObject(input.readLine())
                    assertEquals("STREAM", stream.getString("type"))
                    assertEquals(streamUrl, stream.getString("url"))
                    output.write(JSONObject().put("v", 1).put("type", "STARTED")
                        .put("session", session).toString().plus("\n").toByteArray())
                    output.write(JSONObject().put("v", 1).put("type", "STOP")
                        .put("session", session).toString().plus("\n").toByteArray())
                    output.flush()
                }
            } catch (error: Throwable) {
                serverFailure.set(error)
            } finally {
                server.close()
            }
        }
        val approved = CountDownLatch(1)
        val streaming = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val failed = AtomicReference<String?>()
        peer.start()
        try {
            ReceiverControl.instance.connect(
                Receiver("test", "PixelStream test", "127.0.0.1", server.localPort),
                object : ReceiverControl.Listener {
                    override fun onStatus(status: String) {
                        if (status == "Streaming") streaming.countDown()
                    }
                    override fun onApproved() = approved.countDown()
                    override fun onReceiverStopped() = stopped.countDown()
                    override fun onFailure(reason: String) { failed.set(reason) }
                }
            )
            assertTrue("TV approval did not arrive", approved.await(3, TimeUnit.SECONDS))
            ReceiverControl.instance.sendStream(streamUrl)
            assertTrue("Roku did not acknowledge streaming", streaming.await(3, TimeUnit.SECONDS))
            assertTrue("Roku STOP was not received", stopped.await(3, TimeUnit.SECONDS))
            assertEquals(null, failed.get())
            assertEquals(null, serverFailure.get())
        } finally {
            ReceiverControl.instance.cancel()
            peer.join(1000)
        }
    }
}
