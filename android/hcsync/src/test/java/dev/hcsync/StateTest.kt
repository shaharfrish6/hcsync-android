package dev.hcsync

import org.junit.Assert.*
import org.junit.Test

class StateTest {
    @Test fun classifyMapsStatuses() {
        assertNull(classify(200)); assertNull(classify(201))
        assertEquals(ErrorKind.Auth, classify(401))
        assertEquals(ErrorKind.PlanLimit, classify(402))
        assertEquals(ErrorKind.Server(500), classify(500))
    }

    @Test fun retryable() {
        assertTrue(ErrorKind.Network.retryable); assertTrue(ErrorKind.Server(503).retryable); assertTrue(ErrorKind.Server(429).retryable)
        assertFalse(ErrorKind.Server(404).retryable); assertFalse(ErrorKind.Auth.retryable); assertFalse(ErrorKind.PlanLimit.retryable)
        assertFalse(ErrorKind.BackgroundNotAllowed.retryable); assertFalse(ErrorKind.PermissionDenied(setOf("x")).retryable)
    }

    @Test fun parseUploadUsesServerStoredNotSubmitted() {
        val (stored, rej) = parseUpload("""{"stored":3,"webhook":null,"rejected":[{"id":"a","error":"bad"},{"id":"b","error":"worse"}]}""", 5)!!
        assertEquals(3, stored)
        assertEquals(listOf("a" to "bad", "b" to "worse"), rej)
    }

    @Test fun parseUploadWithoutRejected() {
        assertEquals(2 to emptyList<Pair<String, String>>(), parseUpload("""{"stored":2}""", 2))
        assertNull(parseUpload("not json", 4)) // not the API's reply: the caller retries instead of counting it as stored
        assertNull(parseUpload("""{"ok":true}""", 4))
        assertEquals(1 to listOf("a" to "bad"), parseUpload("""{"stored":1,"rejected":[7,{"id":"a","error":"bad"}]}""", 2)) // malformed entries are skipped, not thrown
    }

    @Test fun debounce() {
        val min = 15 * 60_000L
        assertTrue(debounceDue(1_000_000, 0, min))
        assertFalse(debounceDue(1_000_000, 1_000_000 - 60_000, min))
        assertTrue(debounceDue(1_000_000, 1_000_000 - min, min))
        assertTrue(debounceDue(1_000, 5_000, min)) // clock went backwards
    }

    @Test fun staleTokenKeys() {
        val keys = setOf("key", "token:StepsRecord", "token:SleepRecord", "token:SleepRecord,StepsRecord")
        assertEquals(setOf("token:SleepRecord", "token:SleepRecord,StepsRecord"), staleTokenKeys(keys, setOf("StepsRecord")).toSet())
        assertEquals(3, staleTokenKeys(keys, emptySet()).size)
    }
}

class ConnectTest {
    @Test fun labels() {
        assertEquals("Heart rate", typeInfo("heart_rate").label)
        assertEquals("Daily steps", typeInfo("steps", mapOf("steps" to "Daily steps")).label)
        assertEquals("Body fat", typeInfo("body_fat").label) // unknown types get a readable fallback
        assertTrue(SUPPORTED.keys.all { typeInfo(it).why.isNotBlank() && typeInfo(it).label.first().isUpperCase() })
    }

    @Test fun resultRoundTrip() {
        val cases = listOf(ConnectResult.Connected(42), ConnectResult.Cancelled, ConnectResult.Failed(ErrorKind.Network), ConnectResult.Failed(ErrorKind.Auth),
            ConnectResult.Failed(ErrorKind.PlanLimit), ConnectResult.Failed(ErrorKind.Server(503)), ConnectResult.Failed(ErrorKind.PermissionDenied(setOf("a", "b"))),
            ConnectResult.Failed(ErrorKind.BackgroundNotAllowed), ConnectResult.Failed(ErrorKind.NotConfigured))
        cases.forEach { assertEquals(it, decode(encode(it))) }
        assertTrue((decode(encode(ConnectResult.Failed(ErrorKind.Unavailable(Availability.Unsupported)))) as ConnectResult.Failed).kind is ErrorKind.Unavailable)
        assertEquals(ConnectResult.Cancelled, decode(Encoded(0)))
    }

    @Test fun guidance() {
        assertEquals(ErrorAction.Retry, guidanceFor(ErrorKind.Network, "App").action)
        assertEquals(ErrorAction.Retry, guidanceFor(ErrorKind.Server(502), "App").action)
        assertEquals(ErrorAction.Close, guidanceFor(ErrorKind.Server(404), "App").action)
        assertEquals(ErrorAction.Close, guidanceFor(ErrorKind.Auth, "App").action)
        assertEquals(ErrorAction.Permissions, guidanceFor(ErrorKind.PermissionDenied(emptySet()), "App").action)
        assertEquals(ErrorAction.Close, guidanceFor(ErrorKind.Unavailable(Availability.Unsupported), "App").action)
        assertTrue(guidanceFor(ErrorKind.PlanLimit, "Acme").message.contains("Acme"))
    }

    @Test fun onAccentContrast() {
        assertEquals(0xFFFFFFFF.toInt(), onAccent(0xFF1A5FD0.toInt()))
        assertEquals(0xFF000000.toInt(), onAccent(0xFFFFEB3B.toInt()))
    }

    @Test fun historyIsOptInAndFallsBackTo30() {
        assertEquals(30L, effectiveBackfillDays(365, historyOptIn = false, historyGranted = true))
        assertEquals(30L, effectiveBackfillDays(365, historyOptIn = true, historyGranted = false))
        assertEquals(365L, effectiveBackfillDays(365, historyOptIn = true, historyGranted = true))
        assertEquals(10L, effectiveBackfillDays(10, historyOptIn = false, historyGranted = false))
    }

    @Test fun windowsCoverRangeInAtMost30Days() {
        val now = java.time.Instant.parse("2026-11-08T00:00:00Z")
        val w = backfillWindows(now.minus(java.time.Duration.ofDays(75)), now)
        assertEquals(3, w.size)
        assertEquals(now, w.last().second)
        w.zipWithNext().forEach { (a, b) -> assertEquals(a.second, b.first) }
        assertTrue(w.all { java.time.Duration.between(it.first, it.second).toDays() <= 30 })
    }
}
