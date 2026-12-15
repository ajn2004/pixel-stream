package org.pixelstream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.json.JSONObject
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
        val handoffComplete = CountDownLatch(1)
        val failed = AtomicReference<String?>()
        val handoffFailure = AtomicReference<Throwable?>()
        val handoffCallbackThread = AtomicReference<String?>()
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
            val callerThread = Thread.currentThread().name
            assertTrue(ReceiverControl.instance.sendStream(streamUrl) { result ->
                handoffCallbackThread.set(Thread.currentThread().name)
                result.fold(
                    onSuccess = { handoffComplete.countDown() },
                    onFailure = { handoffFailure.set(it); handoffComplete.countDown() },
                )
            })
            assertFalse("A session must not enqueue a duplicate STREAM", ReceiverControl.instance.sendStream(streamUrl) {})
            assertTrue("STREAM was not acknowledged asynchronously", handoffComplete.await(3, TimeUnit.SECONDS))
            assertEquals(null, handoffFailure.get())
            assertNotEquals("Handoff callback ran on the caller thread", callerThread, handoffCallbackThread.get())
            assertTrue("Roku did not acknowledge streaming", streaming.await(3, TimeUnit.SECONDS))
            assertTrue("Roku STOP was not received", stopped.await(3, TimeUnit.SECONDS))
            assertEquals(null, failed.get())
            assertEquals(null, serverFailure.get())
        } finally {
            ReceiverControl.instance.cancel()
            peer.join(1000)
        }
    }

    @Test fun cancellationDuringQueuedHandoffCannotLeakStreamIntoNextSession() {
        val gatedWriter = GatedWriterExecutor(pauseAtTask = 3)
        val control = ReceiverControl(gatedWriter)
        val firstServer = ServerSocket(0)
        val firstFailure = AtomicReference<Throwable?>()
        val firstPeer = Thread {
            try {
                firstServer.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream()
                    assertEquals("HELLO", JSONObject(input.readLine()).getString("type"))
                    output.write("{\"v\":1,\"type\":\"READY\",\"service\":\"pixelstream\"}\n".toByteArray())
                    output.flush()
                    val connect = JSONObject(input.readLine())
                    val session = connect.getString("session")
                    output.write(JSONObject().put("v", 1).put("type", "APPROVED")
                        .put("session", session).toString().plus("\n").toByteArray())
                    output.flush()
                    input.readLine() // Cancellation must close this session without a queued STREAM.
                }
            } catch (error: Throwable) {
                firstFailure.set(error)
            } finally {
                firstServer.close()
            }
        }
        val firstApproved = CountDownLatch(1)
        val cancellationReported = CountDownLatch(1)
        firstPeer.start()
        control.connect(
            Receiver("first", "first", "127.0.0.1", firstServer.localPort),
            testListener(onApproved = { firstApproved.countDown() }),
        )
        try {
            assertTrue("First approval did not arrive", firstApproved.await(3, TimeUnit.SECONDS))
            assertTrue(control.sendStream(testStreamUrl()) {
                assertTrue(it.isFailure)
                cancellationReported.countDown()
            })
            assertTrue("Writer did not pause before STREAM", gatedWriter.paused.await(3, TimeUnit.SECONDS))
            control.cancel()
            assertTrue("Cancellation was not reported", cancellationReported.await(3, TimeUnit.SECONDS))

            val secondServer = ServerSocket(0)
            val secondFailure = AtomicReference<Throwable?>()
            val secondPeer = Thread {
                try {
                    secondServer.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        val output = socket.getOutputStream()
                        val hello = JSONObject(input.readLine())
                        assertEquals("HELLO", hello.getString("type"))
                        output.write("{\"v\":1,\"type\":\"READY\",\"service\":\"pixelstream\"}\n".toByteArray())
                        output.flush()
                        val connect = JSONObject(input.readLine())
                        assertEquals("CONNECT", connect.getString("type"))
                        val session = connect.getString("session")
                        output.write(JSONObject().put("v", 1).put("type", "APPROVED")
                            .put("session", session).toString().plus("\n").toByteArray())
                        output.flush()
                        socket.soTimeout = 300
                        try {
                            val unexpected = input.readLine()
                            if (unexpected != null) error("Stale control message reached new session: $unexpected")
                        } catch (_: java.net.SocketTimeoutException) {
                            // No stale STREAM was delivered to the new socket.
                        }
                    }
                } catch (error: Throwable) {
                    secondFailure.set(error)
                } finally {
                    secondServer.close()
                }
            }
            val secondApproved = CountDownLatch(1)
            secondPeer.start()
            control.connect(
                Receiver("second", "second", "127.0.0.1", secondServer.localPort),
                testListener(onApproved = { secondApproved.countDown() }),
            )
            gatedWriter.release.countDown()
            assertTrue("Second session approval did not arrive", secondApproved.await(3, TimeUnit.SECONDS))
            secondPeer.join(1000)
            assertEquals(null, secondFailure.get())
            assertEquals(null, firstFailure.get())
        } finally {
            gatedWriter.release.countDown()
            control.cancel()
            firstPeer.join(1000)
            gatedWriter.shutdownNow()
        }
    }

    @Test fun startedAcknowledgementHasABoundedTimeout() {
        val server = ServerSocket(0)
        val control = ReceiverControl(startedTimeoutMs = 100)
        val peer = Thread {
            server.accept().use { socket ->
                val input = socket.getInputStream().bufferedReader()
                val output = socket.getOutputStream()
                input.readLine()
                output.write("{\"v\":1,\"type\":\"READY\",\"service\":\"pixelstream\"}\n".toByteArray())
                output.flush()
                val session = JSONObject(input.readLine()).getString("session")
                output.write(JSONObject().put("v", 1).put("type", "APPROVED")
                    .put("session", session).toString().plus("\n").toByteArray())
                output.flush()
                input.readLine() // STREAM received, deliberately omit STARTED.
            }
            server.close()
        }
        val approved = CountDownLatch(1)
        val timeout = CountDownLatch(1)
        peer.start()
        control.connect(
            Receiver("timeout", "timeout", "127.0.0.1", server.localPort),
            testListener(onApproved = { approved.countDown() }, onFailure = { timeout.countDown() }),
        )
        try {
            assertTrue(approved.await(3, TimeUnit.SECONDS))
            assertTrue(control.sendStream(testStreamUrl()) { result ->
                assertTrue(result.isFailure)
                timeout.countDown()
            })
            assertTrue("Missing STARTED did not time out", timeout.await(3, TimeUnit.SECONDS))
        } finally {
            control.cancel()
            peer.join(1000)
            server.close()
        }
    }

    private fun testStreamUrl() = "http://192.168.1.42:8766/frame.jpg?token=" + "a".repeat(48)

    private fun testListener(
        onApproved: () -> Unit = {},
        onFailure: (String) -> Unit = {},
    ) = object : ReceiverControl.Listener {
        override fun onStatus(status: String) = Unit
        override fun onApproved() = onApproved()
        override fun onReceiverStopped() = Unit
        override fun onFailure(reason: String) = onFailure(reason)
    }

    private class GatedWriterExecutor(private val pauseAtTask: Int) : AbstractExecutorService() {
        private val delegate: ExecutorService = Executors.newSingleThreadExecutor()
        private val taskNumber = AtomicInteger()
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun execute(command: Runnable) {
            val number = taskNumber.incrementAndGet()
            delegate.execute {
                if (number >= pauseAtTask) {
                    paused.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
                command.run()
            }
        }

        override fun shutdown() = delegate.shutdown()
        override fun shutdownNow(): MutableList<Runnable> = delegate.shutdownNow()
        override fun isShutdown() = delegate.isShutdown
        override fun isTerminated() = delegate.isTerminated
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = delegate.awaitTermination(timeout, unit)
    }
}
