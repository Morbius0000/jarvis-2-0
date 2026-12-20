// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class YoutubeSelectedRegionTest {
    private val known = "This is an exact local cue"
    private fun frame(text:String,b:TextBox=TextBox(.13,.32,.78,.66)) =
        Reading(listOf(TextLine(text,b)))
    private val exact = { reading: Reading -> reading.text == known }

    @Test fun selectedUpperAndLeftCropsAdmitOnlyKnownLocalCue() {
        for (crop in listOf(TextBox(.4,.16,.85,.40),TextBox(.02,.48,.36,.65))) {
            val gate=YoutubeSubtitleGate()
            assertEquals("",gate.filter(frame(known),crop).text)
            assertEquals(known,gate.filter(frame(known),crop,knownLocalCue=exact).text)
            assertEquals("",gate.filter(frame("Unknown floating text"),crop,knownLocalCue=exact).text)
        }
    }
    @Test fun adCannotUseOverrideAndOutOfBoundsCueIsRejected() {
        val gate=YoutubeSubtitleGate();val area=TextBox(.2,.13,.85,.26)
        assertEquals("",gate.filter(frame("Skip ad"),area,knownLocalCue={true}).text)
        assertEquals("",gate.filter(frame(known,TextBox(.0,-.4,1.1,.9)),area,knownLocalCue=exact).text)
    }
    @Test fun interruptionSuppressesHeldCueButAllowsAnother() {
        val gate=YoutubeSubtitleGate();val area=TextBox(.1,.25,.8,.38)
        assertEquals(known,gate.filter(frame(known),area,knownLocalCue=exact).text)
        gate.interrupt()
        assertEquals("",gate.filter(frame(known),area,knownLocalCue=exact).text)
        assertEquals("Different cue",gate.filter(frame("Different cue"),area,knownLocalCue={true}).text)
    }
}
