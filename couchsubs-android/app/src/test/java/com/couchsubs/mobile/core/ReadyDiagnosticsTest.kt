package com.couchsubs.mobile.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadyDiagnosticsTest {
    @Test fun reportsIndependentStagesAndKeepsUnknownExplicit() {
        ReadyDiagnostics.reset()
        for (i in 1..100) ReadyDiagnostics.record("ocr", i.toLong())
        ReadyDiagnostics.record("match", 6)
        ReadyDiagnostics.count("miss_unknown")
        val report = ReadyDiagnostics.report()
        assertTrue(report.contains("ocr n=100 p50_ms=50 p95_ms=95"))
        assertTrue(report.contains("match n=1 p50_ms=6 p95_ms=6"))
        assertTrue(report.contains("miss_unknown=1"))
        assertTrue(report.contains("external reference required"))
    }

    @Test fun boundsHistoryAndRejectsUnexpectedLabels() {
        ReadyDiagnostics.reset()
        repeat(1500) { ReadyDiagnostics.record("play_start", it.toLong()) }
        ReadyDiagnostics.record("play_start", -1)
        ReadyDiagnostics.count("untrusted string")
        assertTrue(ReadyDiagnostics.report().contains("play_start n=1024 p50_ms=987 p95_ms=1448"))
        assertFalse(ReadyDiagnostics.report().contains("untrusted string"))
        ReadyDiagnostics.reset()
        assertTrue(ReadyDiagnostics.report().contains("play_start n=0"))
    }
}
