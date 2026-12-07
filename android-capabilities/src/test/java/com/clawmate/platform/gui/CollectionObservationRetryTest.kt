package com.clawmate.platform.gui

import com.wangzan101.mika.core.model.ModelError
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionObservationRetryTest {
    @Test fun eofAndConnectionResetResendWithAnIndependentPool() = runBlocking {
        val original = OkHttpClient.Builder().retryOnConnectionFailure(true).build()
        for (cause in listOf(EOFException(), SocketException("Connection reset by peer"))) {
            val attempts = mutableListOf<Attempt>()
            val result = read(original, attempts) { number ->
                if (number == 1) throw ModelError.Network(cause)
                MATCHED_REPLY
            }

            assertTrue(result.matches)
            assertEquals(listOf(false, false), attempts.map { it.retryInvalidReply })
            assertSame(original, attempts[0].client)
            val retry = attempts[1].client
            assertNotSame(original.connectionPool, retry.connectionPool)
            assertFalse(retry.retryOnConnectionFailure)
            assertEquals(original.callTimeoutMillis, retry.callTimeoutMillis)
        }
    }

    @Test fun retrySendsTheSameRequestOnANewWireConnection() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("warm connection"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setBody(MATCHED_REPLY))
            val client = OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            val wireRequest = Request.Builder().url(server.url("/inspect"))
                .post("same screenshot and prompt".toRequestBody())
                .build()
            fun send(http: OkHttpClient): String = try {
                http.newCall(wireRequest).execute().use { requireNotNull(it.body).string() }
            } catch (failure: IOException) {
                throw ModelError.Network(failure)
            }

            assertEquals("warm connection", send(client))
            val result = requestCollectionObservation(client, request = { http, _ -> send(http) },
                parse = { parseCollectionObservation(it) })
            assertTrue(result.matches)
            val calls = List(3) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            assertEquals(listOf(0, 1, 0), calls.map { it.sequenceNumber })
            assertEquals(List(3) { "same screenshot and prompt" }, calls.map { it.body.readUtf8() })
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun malformedReplyKeepsTheExistingSameClientRetryWithHint() = runBlocking {
        val original = OkHttpClient()
        for (invalid in listOf("not JSON", "{}")) {
            val attempts = mutableListOf<Attempt>()
            val result = read(original, attempts) { number ->
                if (number == 1) invalid else MATCHED_REPLY
            }

            assertTrue(result.matches)
            assertEquals(listOf(Attempt(original, false), Attempt(original, true)), attempts)
        }
    }

    @Test fun anotherDisconnectAfterResendingStopsAfterTwoRequests() = runBlocking {
        val attempts = mutableListOf<Attempt>()
        val terminal = ModelError.Network(SocketException("Connection reset by peer"))
        val failure = runCatching {
            read(OkHttpClient(), attempts) { number ->
                throw if (number == 1) ModelError.Network(EOFException()) else terminal
            }
        }.exceptionOrNull()

        assertSame(terminal, failure)
        assertEquals(listOf(false, false), attempts.map { it.retryInvalidReply })
    }

    @Test fun parseRetryDoesNotCreateAThirdAttemptAfterEof() = runBlocking {
        val original = OkHttpClient()
        val attempts = mutableListOf<Attempt>()
        val terminal = ModelError.Network(EOFException())
        val failure = runCatching {
            read(original, attempts) { number ->
                if (number == 1) "{}" else throw terminal
            }
        }.exceptionOrNull()

        assertSame(terminal, failure)
        assertEquals(listOf(Attempt(original, false), Attempt(original, true)), attempts)
    }

    @Test fun freshRetryDoesNotCreateAThirdAttemptAfterMalformedReply() = runBlocking {
        val attempts = mutableListOf<Attempt>()
        val failure = runCatching {
            read(OkHttpClient(), attempts) { number ->
                if (number == 1) throw ModelError.Network(EOFException())
                "{}"
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(listOf(false, false), attempts.map { it.retryInvalidReply })
    }

    @Test fun otherRequestFailuresDoNotRetry() = runBlocking {
        val original = OkHttpClient()
        for (terminal in listOf(
            ModelError.Network(SocketTimeoutException().apply { initCause(EOFException()) }),
            ModelError.Network(SSLHandshakeException("handshake failed").apply { initCause(EOFException()) }),
            ModelError.Network(UnknownHostException()),
            ModelError.Network(SocketException("Socket closed")),
            ModelError.RateLimited(null),
            IllegalStateException("window changed"),
            CancellationException("cancelled"),
        )) {
            val attempts = mutableListOf<Attempt>()
            val failure = runCatching { read(original, attempts) { throw terminal } }.exceptionOrNull()

            assertSame(terminal, failure)
            assertEquals(listOf(Attempt(original, false)), attempts)
        }
    }

    @Test fun aValidUnmatchedPageDoesNotRetry() = runBlocking {
        val original = OkHttpClient()
        val attempts = mutableListOf<Attempt>()
        val result = read(original, attempts) { """{"matches":false}""" }

        assertFalse(result.matches)
        assertEquals(listOf(Attempt(original, false)), attempts)
    }

    private suspend fun read(client: OkHttpClient, attempts: MutableList<Attempt>, reply: (Int) -> String) =
        requestCollectionObservation(client, request = { current, retryInvalidReply ->
            attempts += Attempt(current, retryInvalidReply)
            reply(attempts.size)
        }, parse = { parseCollectionObservation(it) })

    private data class Attempt(val client: OkHttpClient, val retryInvalidReply: Boolean)

    private companion object {
        const val MATCHED_REPLY = """{"matches":true,"items":[],"end":false}"""
    }
}
