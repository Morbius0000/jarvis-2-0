// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class LiveDubbingPolicyTest {
    @Test fun timedSpeedUsesCadenceAndHonorsEveryManualSetting() {
        for (setting in 100..150 step 5) {
            assertEquals(setting / 100f, LiveDubbingPolicy.timedSpeed(setting, 125, false, null, 0, 0, false), .001f)
        }
        assertEquals(1.05f, LiveDubbingPolicy.timedSpeed(105, 150, true, null, 3500, 7000, true), .001f)
        assertEquals(1.50f, LiveDubbingPolicy.timedSpeed(105, 150, true, 1500, 3500, 7000, true), .001f)
        assertEquals(1.25f, LiveDubbingPolicy.timedSpeed(140, 125, true, 1500, 3500, 7000, false), .001f)
    }

    @Test fun adaptiveSpeedRespectsBaseAndBacklog() {
        assertEquals(1.05f, LiveDubbingPolicy.speed(105, true, 0, 500), 0.001f)
        assertEquals(1.10f, LiveDubbingPolicy.speed(105, true, 1, 500), 0.001f)
        assertEquals(1.20f, LiveDubbingPolicy.speed(105, true, 3, 500), 0.001f)
        assertEquals(1.25f, LiveDubbingPolicy.speed(105, true, 8, 500), 0.001f)
        assertEquals(1.25f, LiveDubbingPolicy.speed(105, true, 0, 11000), 0.001f)
        assertEquals(1.05f, LiveDubbingPolicy.speed(105, false, 8, 11000), 0.001f)
    }
    @Test fun staleUnsubmittedWorkExpires() {
        assertFalse(LiveDubbingPolicy.expired(19_999))
        assertTrue(LiveDubbingPolicy.expired(20_000))
        assertEquals(24, LiveDubbingPolicy.PREPARATION_CAPACITY)
    }
    @Test fun wrappedDialogueIsOneRequestAndSpeakerChangeIsSeparate() {
        val rows = SpokenLine.nativeTurkish("Hakon: Villedor gibi çok şehir vardı.\nDuvarlarıyla dünyadan tecrit edilmiş şehirler...\nAiden: Evet.")
        assertEquals(2, rows.size)
        assertEquals("Villedor gibi çok şehir vardı. Duvarlarıyla dünyadan tecrit edilmiş şehirler...", rows[0].turkish)
        assertEquals("Aiden", rows[1].speaker)
    }
    @Test fun knownHudOnly() {
        assertTrue(LiveDubbingPolicy.isHud("32 m"))
        assertTrue(LiveDubbingPolicy.isHud("AFETZEDE SEZGİSİ'ni R3 ile basılı tutarak kullan."))
        assertTrue(LiveDubbingPolicy.isHud("Son Hikâye Noktasında Yeniden Doğ"))
        assertFalse(LiveDubbingPolicy.isHud("Aiden: 32 m"))
        assertFalse(LiveDubbingPolicy.isHud("Evet."))
    }
    @Test fun statsDistinguishAdmissionFromPlayback() {
        val stats = LiveDubbingStats()
        stats.frame(); stats.pair(); stats.offered(); stats.queued(); stats.prepared(); stats.played()
        stats.offered(); stats.skip("full"); stats.fail("provider")
        val result = stats.snapshot()
        assertEquals(2, result.offered)
        assertEquals(1, result.played)
        assertEquals(1, result.skipped)
        assertEquals(1, result.failed)
        assertEquals("provider", result.lastIssue)
    }
}
