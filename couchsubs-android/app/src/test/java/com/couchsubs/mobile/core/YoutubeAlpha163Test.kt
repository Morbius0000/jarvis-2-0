// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class YoutubeAlpha163Test {
    private val box=TextBox(.12,.65,.82,.77)

    @Test fun switchingAndPortraitCannotReplaceRetainedLandscape() {
        val p=YoutubePreviewPolicy<String>()
        for(i in 0..3) assertNull(p.offer(1920,1080,i*250L,"video$i"))
        assertEquals("video0",p.offer(1920,1080,1000L,"video4"))
        assertNull(p.offer(1920,1080,1250L,"transition")?.takeIf { it=="transition" })
        p.interrupt()
        for(i in 0..7)assertNull(p.offer(1080,1920,1500+i*250L,"recents"))
        p.reset()
        for(i in 0..3)assertNull(p.offer(1080,1920,4000+i*250L,"portrait$i"))
        assertEquals("portrait0",p.offer(1080,1920,5000L,"portrait4"))
    }
    @Test fun separateNormalizedRegionsSurviveBothRotations() {
        val wide=CropRegion(.64,.94,.16,.88)
        val tall=CropRegion(.33,.71,.04,.95)
        val p=YoutubeCropProfiles(wide)
        assertEquals(wide,p.geometry(1920,1080))
        assertEquals(wide,p.save(tall,true))
        assertEquals(tall,p.geometry(720,1280))
        assertEquals(wide,p.geometry(1280,720))
    }
    @Test fun fragmentsNeedExactUniqueCueAndNearbyFreshGeometry() {
        val f=YoutubeFragments()
        val keys=mapOf("this is the very first test" to 1)
        assertNull(f.complete("this is the very",box,0,keys))
        assertEquals("this is the very first test",f.complete("first test",box,200,keys))
        fun reject(at:Long, target:TextBox=box, map:Map<String,Int> = keys) {
            assertNull(f.complete("this is the very",box,1000,map))
            assertNull(f.complete("first test",target,at,map))
        }
        reject(1500)
        reject(1210,TextBox(.1,.1,.8,.23))
        reject(1210,map=keys+("first test" to 1))
        reject(1210,map=mapOf("this is the very first test" to 2))
        f.complete("this is the very",box,2000,keys); f.reset()
        assertNull(f.complete("first test",box,2200,keys))
    }
    @Test fun actualPrivatePackageWrappedAndSuccessiveOcrResolveToSameLocalPcm() {
        val zip=File(System.getProperty("jarvis.readyFixture").orEmpty())
        assumeTrue(zip.isFile)
        val dir=Files.createTempDirectory("a163-test").toFile()
        try {
            val p=ReadyDubbingPack.install(zip,dir)
            assertEquals(52,p.cues.size); assertEquals(49,p.assets.size)
            val counts=p.cues.groupingBy { ReadyDubbingResolver.normalize(it.english) }.eachCount()
            val cue=p.cues.first { c ->
                val words=c.english.split(' ')
                words.size>=6 && (counts[ReadyDubbingResolver.normalize(c.english)]==1) &&
                    ReadyDubbingResolver.normalize(words.take(4).joinToString(" ")).length>=12 &&
                    ReadyDubbingResolver.normalize(words.take(4).joinToString(" ")) !in counts &&
                    ReadyDubbingResolver.normalize(words.drop(4).joinToString(" ")) !in counts
            }
            val split=cue.english.split(" ").let { it.take(4).joinToString(" ") to it.drop(4).joinToString(" ") }
            var played=0
            val s=ReadyDubbingSession({}, { pack,hit,_,_ ->
                assertEquals(cue.id,hit.cue.id)
                assertEquals(cue.voiceId,hit.cue.voiceId)
                assertEquals(pack.assets.getValue(hit.cue.render).samples*2,pack.pcm(hit.cue.render).size)
                played++
                true
            }, { _,_,_ -> error("No fallback for local cues") })
            s.select(p,false)
            fun row(text:String)=TextLine(text,box,confidence=.99f)
            s.observe(Reading(listOf(row(split.first),row(split.second))),0,true,youtube=true)
            // force new appearances to separately test temporal completion
            s.interrupt()
            s.observe(Reading(listOf(row(split.first))),1000,true,youtube=true)
            assertEquals(1,played)
            s.observe(Reading(listOf(row(split.second))),1200,true,youtube=true)
            assertEquals(2,played)
            s.observe(Reading(listOf(row(cue.english))),1250,true,youtube=true)
            assertEquals(2,played)
        } finally { dir.deleteRecursively() }
    }
}
