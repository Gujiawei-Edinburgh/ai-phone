package dev.aiphone

import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    private val video = Mode(video = true, offline = true)

    @Test fun duplicateStartDoesNotReplaceTheRunningSession() {
        val starting = Session().start(1, video)
        assertSame(starting, starting.start(2, Mode(false, false)))
        assertSame(starting, starting.ready(2))
        val active = starting.ready(1)
        assertEquals(Phase.ACTIVE, active.phase)
        assertSame(active, active.start(2, video))
        assertEquals(Session(), active.stop().end(1, 0))
    }

    @Test fun stoppingDuringStartupRejectsLateReady() {
        val stopping = Session().start(1, video).stop()
        assertEquals(Phase.STOPPING, stopping.phase)
        assertSame(stopping, stopping.ready(1))
        assertSame(stopping, stopping.stop())
        assertSame(stopping, stopping.start(2, video))
    }

    @Test fun oldBinderCallbacksCannotStopANewSession() {
        val failed = Session().start(1, video).end(1, 42)
        assertEquals(42, failed.error)
        val next = failed.start(2, video)
        assertEquals(0, next.error)
        assertSame(next, next.end(1, 99))
        assertSame(next, next.ready(1))
    }

    @Test fun annexBPreservesStartCodesAndConvertsAllLengthPrefixedNals() {
        val alreadyFramed = byteArrayOf(0,0,1,0x65)
        assertSame(alreadyFramed, annexB(alreadyFramed))
        assertArrayEquals(byteArrayOf(0,0,0,1,0x67,2,0,0,0,1,0x68),
            annexB(byteArrayOf(0,0,0,2,0x67,2,0,0,0,1,0x68)))
        assertThrows(IllegalArgumentException::class.java) {
            annexB(byteArrayOf(0,0,0,9,0x65))
        }
    }
}
