package app.tapir.agent.cloud

import app.tapir.agent.cloud.FakeServer.Companion.json
import app.tapir.agent.cloud.internal.RetryPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetryAndCancelTest {

    private val overloaded = json(529, """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")
    private val done = FakeServer.sse(
        FakeServer.events(
            "message_start" to """{"type":"message_start","message":{"model":"m","usage":{"input_tokens":1}}}""",
            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
            "message_stop" to """{"type":"message_stop"}""",
        ),
    )

    @Test
    fun retryAfterIsHonouredAndRetryingEventsAreSent() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(
                json(429, """{"type":"error","error":{"type":"rate_limit_error","message":"slow"}}""", mapOf("retry-after" to "3")),
                overloaded,
                done,
            )
            val delays = mutableListOf<Long>()
            val events = mutableListOf<CloudEvent>()
            val result = server.claude(retry = noWaitRetry(delays)).generate(Fixtures.simple()) { events += it }
            assertTrue(result is CloudResult.Ok)
            assertEquals(3, server.requests.size)
            assertEquals(3000L, delays[0])
            assertTrue(delays[1] in 500L..1000L, "second backoff ${delays[1]} is jittered 50-100% of 1000 ms")
            assertEquals(listOf(2, 3), events.filterIsInstance<CloudEvent.Retrying>().map { it.nextAttempt })
        }
    }

    @Test
    fun overlongRetryAfterIsNotWaitedFor() = runBlocking<Unit> {
        FakeServer().use { server ->
            server.enqueue(json(429, """{"type":"error","error":{"type":"rate_limit_error","message":"slow"}}""", mapOf("retry-after" to "120")))
            val delays = mutableListOf<Long>()
            val result = server.claude(retry = noWaitRetry(delays)).generate(Fixtures.simple())
            assertEquals(CloudError.RateLimited(120_000, "slow", 429), (result as CloudResult.Err).error)
            assertEquals(1, server.requests.size)
            assertTrue(delays.isEmpty())
        }
    }

    @Test
    fun backoffIsExponentialWithJitterAndCapped() {
        val policy = RetryPolicy(random = Random(42))
        repeat(50) {
            assertTrue(policy.delayFor(1, null)!! in 250L..500L)
            assertTrue(policy.delayFor(2, null)!! in 500L..1000L)
            assertTrue(policy.delayFor(10, null)!! in 4000L..8000L)
        }
        assertEquals(1234L, policy.delayFor(1, 1234))
        assertNull(policy.delayFor(1, 31_000))
    }

    @Test
    fun cancellationClosesTheConnectionPromptly() = runBlocking<Unit> {
        val clientGone = CountDownLatch(1)
        FakeServer().use { server ->
            server.enqueue(
                Responder { ex ->
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, 0)
                    val out = ex.responseBody
                    out.write(
                        ("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"model\":\"m\"}}\n\n" +
                            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"hi\"}}\n\n")
                            .toByteArray(),
                    )
                    out.flush()
                    try {
                        repeat(400) {
                            Thread.sleep(50)
                            out.write(": keep-alive\n".toByteArray())
                            out.flush()
                        }
                    } catch (_: IOException) {
                        clientGone.countDown()
                    } catch (_: InterruptedException) {
                        // server shut down
                    }
                },
            )
            val firstDelta = CompletableDeferred<Unit>()
            val call = async(Dispatchers.Default) {
                server.claude(timeouts = Timeouts(2_000, 30_000)).generate(Fixtures.simple()) { firstDelta.complete(Unit) }
            }
            withTimeout(5_000) { firstDelta.await() }
            val started = System.nanoTime()
            call.cancel()
            withTimeout(2_000) { call.join() }
            assertTrue(call.isCancelled)
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue(ms < 1_500, "cancellation took $ms ms")
            assertTrue(clientGone.await(3, TimeUnit.SECONDS), "server saw the connection close")
        }
    }

    /**
     * A server that goes silent mid-stream: the call ends at once all the same, nothing the server
     * sends after the cancel reaches the caller, and the connection closes once the reader wakes.
     */
    @Test
    fun cancellationDoesNotWaitForASilentServerAndNothingFollowsIt() = runBlocking<Unit> {
        val clientGone = CountDownLatch(1)
        FakeServer().use { server ->
            server.enqueue(
                Responder { ex ->
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, 0)
                    val out = ex.responseBody
                    out.write(
                        ("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"model\":\"m\"}}\n\n" +
                            "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"hi\"}}\n\n")
                            .toByteArray(),
                    )
                    out.flush()
                    try {
                        Thread.sleep(3_000) // the client's read waits for bytes all this time
                        out.write(
                            ("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"late\"}}\n\n")
                                .toByteArray(),
                        )
                        out.flush()
                        repeat(100) {
                            Thread.sleep(50)
                            out.write(": keep-alive\n".toByteArray())
                            out.flush()
                        }
                    } catch (_: IOException) {
                        clientGone.countDown()
                    } catch (_: InterruptedException) {
                        // server shut down
                    }
                },
            )
            val firstDelta = CompletableDeferred<Unit>()
            val late = CopyOnWriteArrayList<CloudEvent>()
            val call = async(Dispatchers.Default) {
                server.claude(timeouts = Timeouts(2_000, 30_000)).generate(Fixtures.simple()) {
                    if (it is CloudEvent.AnswerDelta && "late" in it.text) late += it
                    firstDelta.complete(Unit)
                }
            }
            withTimeout(5_000) { firstDelta.await() }
            val started = System.nanoTime()
            call.cancel()
            withTimeout(2_000) { call.join() }
            assertTrue(call.isCancelled)
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue(ms < 1_000, "cancellation took $ms ms")
            assertTrue(clientGone.await(8, TimeUnit.SECONDS), "server saw the connection close")
            assertTrue(late.isEmpty(), "an event after the cancel reached the caller: $late")
        }
    }

    /** A call that ends normally leaves its connection open for the next one (keep-alive). */
    @Test
    fun aFinishedCallKeepsTheConnectionForTheNext() = runBlocking<Unit> {
        FakeServer().use { server ->
            val ports = CopyOnWriteArrayList<Int>()
            server.enqueue(Responder { ex -> ports += ex.remoteAddress.port; done.respond(ex) })
            val client = server.claude()
            repeat(3) { assertTrue(client.generate(Fixtures.simple()) is CloudResult.Ok) }
            assertEquals(3, ports.size)
            assertEquals(1, ports.toSet().size, "one connection for all three: $ports")
        }
    }
}
