package com.clawmate.platform.memory

import org.junit.Assert.*
import org.junit.Test

class MemorySyncSessionTest {
    private var now = 20L
    private val requests = mutableListOf<String>()
    private val releases = mutableListOf<String>()
    private var deny = false
    private val session = MemorySyncSession({ now }, {
        requests.add(it)
        if (deny) throw SecurityException("denied")
    }, releases::add, {})

    @Test fun confirmedForegroundRunGetsOneBoundedWindowPerDeparture() {
        session.resume()
        session.pause()
        assertTrue(requests.isEmpty())
        session.resume()
        val id = session.begin()
        assertTrue(session.state(id)!!.ready)
        session.pause()
        session.pause()
        val ticket = requests.single()
        assertFalse(session.state(id)!!.ready)
        now += 1000
        assertEquals(MemorySyncSession.WINDOW_MS - 1000, session.grant(ticket))
        assertTrue(session.state(id)!!.ready)
        session.resume()
        assertEquals(listOf(ticket), releases)
        assertEquals(0, session.state(id)!!.interruptions)
    }

    @Test fun expiryCountsOnceEvenIfScreenSleepDelayedTheCallback() {
        session.resume()
        val id = session.begin()
        session.pause()
        val ticket = requests.single()
        session.grant(ticket)
        now += MemorySyncSession.WINDOW_MS
        assertEquals(MemorySyncSession.State(false, 1), session.state(id))
        session.interrupt(ticket)
        session.resume()
        assertEquals(MemorySyncSession.State(true, 1), session.state(id))
        assertEquals(listOf(ticket), releases)
    }

    @Test fun resumeObservesElapsedDeadlineAndIgnoresOldServiceCallbacks() {
        session.resume()
        val id = session.begin()
        session.pause()
        val old = requests.single()
        now += MemorySyncSession.WINDOW_MS + 1
        session.resume()
        session.pause()
        val next = requests.last()
        assertNotEquals(old, next)
        assertEquals(0L, session.grant(old))
        session.interrupt(old)
        assertFalse(session.state(id)!!.ready)
        session.grant(next)
        assertEquals(MemorySyncSession.State(true, 1), session.state(id))
    }

    @Test fun denialWaitsForForegroundAndHiddenStartsDoNotLaunchServices() {
        val id = session.begin()
        assertFalse(session.state(id)!!.ready)
        assertTrue(requests.isEmpty())
        session.resume()
        deny = true
        session.pause()
        assertEquals(MemorySyncSession.State(false, 1), session.state(id))
        assertEquals(requests, releases)
        session.resume()
        assertEquals(MemorySyncSession.State(true, 1), session.state(id))
    }

    @Test fun cancellationDestructionAndStaleFinishCannotAffectTheNextRun() {
        session.resume()
        val old = session.begin()
        assertThrows(IllegalStateException::class.java) { session.begin() }
        session.pause()
        val ticket = requests.single()
        session.finish(old)
        assertNull(session.state(old))
        assertEquals(listOf(ticket), releases)
        val next = session.begin()
        session.finish(old)
        session.interrupt(ticket)
        assertEquals(0L, session.grant(ticket))
        assertEquals(MemorySyncSession.State(false, 0), session.state(next))
        session.close()
        assertNull(session.state(next))
    }
}
