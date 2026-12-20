// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Alpha17FinalAuditTest {
    private fun cue(id: String, text: String, scene: String, order: Int, who: String, previous: String? = null) =
        ReadyCue(id,text,"Sentetik $id",scene,order,who,"synthetic-$who","",previous,emptyList())

    private fun pack(cues: List<ReadyCue>, block: (ReadyDubbingPack) -> Unit) {
        val root = Files.createTempDirectory("a17-audit").toFile()
        try {
            val rows = cues.map { c -> JSONObject().put("line_id",c.id).put("scene",c.scene)
                .put("source_order",c.order).put("character",c.character).put("english_original",c.english)
                .put("ocr_key",ReadyDubbingResolver.normalize(c.english)).put("turkish",c.turkish)
                .put("voice_id",c.voiceId).put("predecessor_id",c.predecessor ?: JSONObject.NULL)
                .put("prefetch_candidates",JSONArray()) }
            val zip = File(root,"fixture.zip")
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("manifest.json"))
                it.write(JSONObject().put("schema","jarvis.ready-dubbing.2").put("assets",JSONObject())
                    .put("cues",JSONArray(rows)).toString().toByteArray())
                it.closeEntry()
            }
            block(ReadyDubbingPack.install(zip,File(root,"installed")))
        } finally { root.deleteRecursively() }
    }

    private fun read(vararg rows: String) = Reading(rows.map { TextLine(it,confidence=.99f) })

    @Test fun explicitSpeakerCanDisambiguateButNotGuessSameSpeakerDuplicate() {
        val text="Stay beside the open door"
        val ada=cue("ada",text,"one",1,"Ada")
        val mira=cue("mira",text,"two",1,"Mira")
        val adaAgain=ada.copy(id="ada2",order=2)
        val r=ReadyDubbingResolver(listOf(ada,mira,adaAgain))
        assertEquals(ReadyResolution.Ambiguous,r.resolve(text,1,1,"one","Ada"))
        assertEquals("mira",(r.resolve(text,1,1,"two","Mira") as ReadyResolution.Hit).cue.id)
        pack(listOf(ada,mira,adaAgain)) { p ->
            val ids=mutableListOf<String>()
            val s=ReadyDubbingSession({}, { _,h,_,_ -> ids.add(h.cue.id) }, { _,_,_ -> error("unexpected fallback") })
            s.select(p,true)
            s.observe(read(text),100,true)
            assertTrue(ids.isEmpty())
            s.observe(read("Mira: $text"),110,true)
            s.observe(read("Mira: $text"),120,true)
            assertEquals(listOf("mira"),ids)
        }
    }

    @Test fun hudAndSingleFreshAlienCaptionDoNotCancelCurrentScene() {
        val opening=cue("opening","Follow me into the garden","one",0,"Ada")
        val next=cue("next","I can see the wooden bridge","one",1,"Mira","opening")
        val near=cue("near","Go now","one",2,"Ada","next")
        val hud=cue("hud","Yes","one",87,"Ada","other")
        val alien=cue("alien","We should search the back room","two",1,"Ada")
        pack(listOf(opening,next,near,hud,alien)) { p ->
            val ids=mutableListOf<String>()
            val s=ReadyDubbingSession({}, { _,h,_,_ -> ids.add(h.cue.id) }, { _,_,_ -> error("unexpected fallback") })
            s.select(p,true)
            s.observe(read(opening.english),100,true)
            val epoch=s.epoch
            s.observe(read(hud.english),105,true)
            s.observe(read(alien.english),110,true)
            s.observe(read(alien.english),111,false)
            assertEquals(epoch,s.epoch)
            s.observe(read(next.english),120,true)
            s.observe(read(near.english),130,true)
            s.observe(read(near.english),131,true)
            assertEquals(listOf("opening","next","near"),ids)
            s.observe(read(alien.english),140,true)
            s.observe(read(alien.english),150,true)
            assertTrue(s.epoch>epoch)
            assertEquals("alien",ids.last())
        }
    }

    @Test fun offThreadProviderPreflightStillBlocksSimilarKnownCue() {
        val known=cue("known","Follow me into the garden immediately","one",0,"Ada")
        pack(listOf(known)) { p ->
            var guard: (() -> Boolean)? = null
            val s=ReadyDubbingSession({}, { _,_,_,_ -> true }, { _,_,_ -> error("direct fallback") },
                guardedFallback={ _,_,_,safe -> guard=safe; true })
            s.select(p,true)
            s.observe(read("Ada: ${known.english}"),100,true)
            s.observe(Reading.Empty,105,true); s.observe(Reading.Empty,110,true)
            // This is a cropped known cue, not eligible for local exact/fuzzy.
            s.observe(read("Ada: Follow me into the garden"),120,true)
            s.observe(read("Ada: Follow me into the garden"),130,true)
            assertFalse(checkNotNull(guard).invoke())
        }
    }

    @Test fun oldPreparedLineDoesNotPlayOverNewerReadyLineAndNewEpochIsIndependent() {
        val fence=ReadyPlaybackFence()
        fence.mark(1,140)
        assertTrue(fence.overtaken(1,120)); assertFalse(fence.overtaken(1,140))
        assertFalse(fence.overtaken(1,150)); assertFalse(fence.overtaken(2,100))
        fence.mark(2,105); fence.mark(1,190)
        assertTrue(fence.overtaken(1,200)); assertFalse(fence.overtaken(2,106))
        assertFalse(ReadyPlaybackFence.expired(4099,100))
        assertTrue(ReadyPlaybackFence.expired(4100,100))
    }
}
