package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.json.JSONObject
import org.json.JSONArray
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

class ReadyDubbingPackTest {
    private fun fixture() = File(System.getProperty("jarvis.readyFixture") ?: "").also { assumeTrue(it.isFile) }
    private fun temporary(block:(File)->Unit) {
        val dir=Files.createTempDirectory("ready-pack-test").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }
    private fun synthetic(dir:File, variant: Int = 0, conflictingVoice: Boolean = false):File {
        val assets=JSONObject()
        val rows=JSONArray()
        val waves=linkedMapOf<String,ByteArray>()
        for(i in 0..3){
            val raw=ByteBuffer.allocate(44+16).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(52).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(44100).putInt(88200)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(16)
            repeat(8){ raw.putShort((variant*100+i*10+it).toShort()) }
            val bytes=raw.array();val name="playback-wav/w$i.wav"
            val sha=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
            waves[name]=bytes
            val w=JSONObject().put("path",name).put("sha256",sha).put("length_bytes",bytes.size)
                .put("sample_rate_hz",44100).put("sample_count",8)
            assets.put("a$i",JSONObject().put("voice_id",if (conflictingVoice && i==1) "other" else "v$i").put("spoken_turkish","TR$i").put("playback_wav",w))
        }
        for (i in 0..4){
            val r=if(i==4)0 else i;val text=if(r==0)"I understand now" else "This is synthetic cue $r variant $variant"
            val asset=assets.getJSONObject("a$r")
            rows.put(JSONObject().put("line_id","cue$i").put("english_original",text)
                .put("ocr_key",ReadyDubbingResolver.normalize(text)).put("turkish","TR$r")
                .put("scene","S").put("source_order",i).put("character",if(i==1)"Mine" else "Dilara").put("voice_id",asset.getString("voice_id"))
                .put("render_ref","a$r").put("wav",asset.getJSONObject("playback_wav"))
                .put("predecessor_id",if(i==0) JSONObject.NULL else "cue${i-1}")
                .put("prefetch_candidates",JSONArray((i+1..minOf(4,i+3)).map{"cue$it"})))
        }
        val manifest=JSONObject().put("schema","jarvis.ready-dubbing.1").put("assets",assets).put("cues",rows)
        return File(dir,"fixture.zip").also { zip ->
            ZipOutputStream(zip.outputStream()).use { z ->
                (waves + ("manifest.json" to manifest.toString().toByteArray())).forEach { (n,b) ->
                    z.putNextEntry(ZipEntry(n)); z.write(b);z.closeEntry()
                }
            }
        }
    }
    @Test fun localCapacityRetryNeedsFreshEvidenceAndCannotRepeat() = temporary { dir ->
        val pack = ReadyDubbingPack.install(synthetic(dir), File(dir, "packs"))
        for (succeed in listOf(true, false)) {
            val times = mutableListOf<Long>()
            val session = ReadyDubbingSession({}, { _, _, _, _ -> error("unused") },
                { _, _, _ -> error("live") }, timedAdmit = { _, _, _, at, frame, _, _, _ ->
                    times.add(at)
                    frame!!.full = times.size == 1 || !succeed
                    !frame.full
                })
            session.select(pack, false)
            val reading = Reading(listOf(TextLine(pack.cues[1].english, confidence = .99f)))
            for (at in listOf(10L, 10L, 20L, 30L, 40L)) {
                session.observe(reading, at, true, trace = ReadyDiagnostics.frame(at))
            }
            assertEquals(listOf(10L, 10L), times)
        }
    }

    @Test fun budgetChangesOnlySpeechScope() {
        assertEquals("custom", DubPolicy.instruction("custom", 2000, 900))
        val instruction = DubPolicy.dialogue("Mira") { DubPolicy.instruction("custom", 2000, 900)!! }
        assertTrue(instruction.contains("1000 ms") && instruction.contains("Mira"))
        assertNull(DubPolicy.instruction(null, 2000, 0))
        assertEquals(1000L, DubPolicy.remaining(2000, 48000, 48000, 1f))
        assertEquals(1.08f, DubPolicy.speed(1.4f, 100, true), .001f)
        assertEquals(1.2f, DubPolicy.speed(1.2f, 120, false), .001f)
    }

    @Test fun virtualGroupKeepsLocalAssetsNamespacesAndConservativeSelection() = temporary { dir ->
        val root = File(dir,"packs")
        val a = ReadyDubbingPack.install(synthetic(dir), root)
        val b = ReadyDubbingPack.install(synthetic(dir, variant = 1), root)
        val ids = listOf(a.id, b.id)
        val group = ReadyDubbingPack.openGroup(root, ids)
        assertEquals(group.id, ReadyDubbingPack.openGroup(root, ids.reversed()).id)
        assertEquals(10, group.cues.size)
        assertEquals(10, group.cues.map { it.id }.distinct().size)
        assertEquals(2, group.cues.map { it.scene }.distinct().size)
        val r = ReadyDubbingResolver(group.cues)
        assertEquals(ReadyResolution.Ambiguous,r.resolve("I understand now",1,1))
        for (p in listOf(a,b)) {
            val source = p.cues[1]
            val hit = r.resolve(source.english,1,2,speaker = source.character) as ReadyResolution.Hit
            assertEquals("${p.id}:${source.id}",hit.cue.id)
            assertArrayEquals(p.pcm(source.render),group.pcm(hit.cue.render))
            assertTrue(hit.prefetch.all { it.startsWith("${p.id}:") })
            assertEquals(ReadyResolution.Ambiguous,r.resolve("I understand now",1,3,speaker = "Dilara"))
        }
        assertFalse(group.pcm("${a.id}:a1").contentEquals(group.pcm("${b.id}:a1")))
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.openGroup(root,listOf(a.id,a.id)) }
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.openGroup(root,listOf(a.id,"../outside")) }
        val c = ReadyDubbingPack.install(synthetic(dir, variant = 2, conflictingVoice = true), root)
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.openGroup(root,listOf(a.id,c.id)) }
        assertEquals(a.id, ReadyDubbingPack.openGroup(root,listOf(a.id)).id)
    }

    @Test fun reopenRequiresNoOriginalZipAndRejectsDiskChanges() = temporary { dir ->
        val zip=synthetic(dir);val root=File(dir,"packs")
        val pack=ReadyDubbingPack.install(zip,root)
        assertTrue(zip.delete())
        val fresh=ReadyDubbingPack.openInstalled(root,pack.id)
        assertEquals(pack.cues,fresh.cues)
        assertArrayEquals(pack.pcm("a0"),fresh.pcm("a0"))
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.openInstalled(root,"../outside") }
        val target=File(File(root,pack.id),"${pack.assets.getValue("a0").sha}.wav")
        val bytes=target.readBytes()
        val elsewhere=File(dir,"external.wav").apply { writeBytes(bytes) }
        assertTrue(target.delete())
        Files.createSymbolicLink(target.toPath(),elsewhere.toPath())
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.openInstalled(root,pack.id) }
        assertTrue(target.delete())
        bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte()
        target.writeBytes(bytes)
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.openInstalled(root,pack.id) }
    }
    @Test fun repeatedCueIdentityAndSlotOrderSurviveFastMixedSpeakers() = temporary { dir ->
        val p=ReadyDubbingPack.install(synthetic(dir),File(dir,"packs"));val r=ReadyDubbingResolver(p.cues)
        fun hit(n:Int,t:Int=0,app:Long=1,anchor:String?=null,order:Int?=null):ReadyResolution.Hit {
            val c=p.cues[n]
            return (r.resolve(c.english,1,app,"S",c.character,anchor,order,t) as ReadyResolution.Hit).also {
                assertEquals(c.id,it.cue.id);assertEquals(c.order,it.cue.order)
            }
        }
        assertEquals(ReadyResolution.Ambiguous,r.resolve(p.cues[0].english,1,1,"S"))
        val first=hit(0,order=0); assertTrue(r.commit(1,1,0))
        hit(1,t=1,anchor=first.cue.id); assertTrue(r.commit(1,1,1))
        assertEquals(ReadyResolution.AlreadyPlayed,r.resolve(p.cues[1].english,1,1,"S",turn=1))
        assertEquals(ReadyResolution.AlreadyPlayed,r.resolve(p.cues[0].english,1,1,"S",turn=0))
        hit(2,app=2,anchor="cue1"); assertTrue(r.commit(1,2))
        val later=hit(4,app=3,anchor="cue2") // cue3 missing, unique two-link recovery
        assertEquals(first.cue.render,later.cue.render)
        assertNotEquals(first.cue.id,later.cue.id)
        assertEquals(4,later.cue.order);assertTrue(r.commit(1,3))
        assertEquals(ReadyResolution.AlreadyPlayed,r.resolve(p.cues[4].english,1,3,"S"))
        assertEquals(ReadyResolution.Ambiguous,r.resolve(p.cues[4].english,1,4,"S",anchor="cue4"))
    }
    @Test fun twentyFastTurnsAreAdmittedOnceAndResetRejectsOldWorkBeforeFirstNewFrame() {
        val cues=(0..19).map { i ->
            ReadyCue("id$i","Explicit local cue $i","TR","S",i,if(i%2==0)"Mine" else "Dilara",
                "v${i%2}","wav$i",if(i==0)null else "id${i-1}",emptyList())
        }
        val r=ReadyDubbingResolver(cues)
        for(c in cues){
            val appearance=c.order.toLong()/2
            val slot=c.order%2
            val hit=r.resolve(c.english,2,appearance,"S",c.character,c.predecessor,turn=slot) as ReadyResolution.Hit
            assertEquals(c.id,hit.cue.id);assertEquals(c.order,hit.cue.order);assertTrue(r.commit(2,appearance,slot))
            assertFalse(r.commit(2,appearance,slot))
        }
        r.activate(3)
        assertEquals(ReadyResolution.AlreadyPlayed,r.resolve(cues[0].english,2,99,"S"))
        assertFalse(r.commit(2,99))
        assertTrue(r.resolve(cues[0].english,3,0,"S") is ReadyResolution.Hit)
    }
    @Test fun conflictingRecoveryAndLocalFailuresDoNotEnterLiveRoute() {
        val repeat="I see what you did"
        fun c(id:String,n:Int,text:String,previous:String?)=ReadyCue(id,text,"TR","S",n,"Mine","v",id,previous,emptyList())
        val r=ReadyDubbingResolver(listOf(c("a",0,"Opening anchor",null),
            c("x",1,repeat,"a"),c("y",2,repeat,"x")))
        val ambiguous=r.resolve(repeat,1,1,"S",anchor="a")
        assertEquals(ReadyResolution.Ambiguous,ambiguous)
        assertFalse(ambiguous.allowsLiveFallback(true))
        assertFalse(ReadyResolution.AlreadyPlayed.allowsLiveFallback(true))
        val hit=r.resolve(repeat,1,1,"S",anchor="a",trustedOrder=2) as ReadyResolution.Hit
        assertEquals("y",hit.cue.id); assertFalse(hit.allowsLiveFallback(true))
        assertFalse(ReadyResolution.Miss.allowsLiveFallback(false))
        assertTrue(ReadyResolution.Miss.allowsLiveFallback(true))
    }
    @Test fun latePrefetchCannotOverwriteNewEpochOrNewTicket() = temporary { dir ->
        val pack=ReadyDubbingPack.install(synthetic(dir),File(dir,"packs"))
        val cache=ReadyPcmCache();val worker=Executors.newSingleThreadExecutor()
        fun delayed(epoch:Long,newEpoch:Long){
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val old=worker.submit { cache.warm(epoch,pack,listOf("a0")) {
                entered.countDown();check(release.await(4,TimeUnit.SECONDS));pack.pcm(it)
            } }
            try {
                assertTrue(entered.await(4,TimeUnit.SECONDS))
                cache.activate(newEpoch,pack.id)
                cache.warm(newEpoch,pack,listOf("a1"))
            } finally { release.countDown() }
            old.get(4,TimeUnit.SECONDS)
            assertNull(cache.read(newEpoch,pack.id,"a0"))
            val b=requireNotNull(cache.read(newEpoch,pack.id,"a1"))
            b[0]=(b[0].toInt() xor 1).toByte()
            assertArrayEquals(pack.pcm("a1"),cache.read(newEpoch,pack.id,"a1"))
        }
        try {
            cache.activate(1,pack.id)
            delayed(1,2)
            delayed(2,2)
            assertThrows(IllegalArgumentException::class.java) { cache.activate(2,null) }
            cache.activate(3,null)
            assertNull(cache.read(3,pack.id,"a1"))
        } finally { worker.shutdownNow() }
    }
    @Test fun realArchiveMapsEveryCueAndKeepsOfflinePcm() = temporary { dir ->
        val zip=fixture()
        val pack=ReadyDubbingPack.install(zip,dir)
        assertEquals(52,pack.cues.size)
        assertEquals(49,pack.assets.size)
        pack.cues.forEach { r -> assertEquals(pack.assets.getValue(r.render).samples*2,pack.pcm(r.render).size) }
        val tx=ReadyDubbingResolver(pack.cues)
        val grouped=pack.cues.groupBy { ReadyDubbingResolver.normalize(it.english) }
        assertEquals(4,grouped.count { it.value.size>1 })
        var currentEpoch=0L
        grouped.values.forEach { rows ->
            for (r in rows) {
                val epoch=++currentEpoch
                if(rows.size>1)assertEquals(ReadyResolution.Ambiguous,tx.resolve(r.english,epoch,1))
                assertEquals(ReadyResolution.Ambiguous,tx.resolve(r.english,epoch,1,r.scene,"Wrong voice",r.predecessor?:"scene-start"))
                val h=tx.resolve(r.english,epoch,1,r.scene,r.character,r.predecessor?:"scene-start",trustedOrder=r.order) as ReadyResolution.Hit
                assertEquals(r.render,h.cue.render)
                assertEquals(r.id,h.cue.id)
                assertEquals(r.order,h.cue.order)
                assertTrue(h.prefetch.size<=3)
                assertTrue(tx.commit(epoch,1))
                assertEquals(ReadyResolution.AlreadyPlayed,tx.resolve(r.english,epoch,1))
            }
        }
        assertEquals(pack.id,ReadyDubbingPack.install(zip,dir).id)
    }
    @Test fun prefetchKeepsOnlyThreeAndDiscardsStaleEpoch() = temporary { dir ->
        val pack=ReadyDubbingPack.install(synthetic(dir),File(dir,"packs"))
        val keys=pack.assets.keys.take(4)
        val c=ReadyPcmCache()
        c.activate(1,pack.id);c.warm(1,pack,keys)
        keys.take(3).forEach { assertArrayEquals(pack.pcm(it),c.read(1,pack.id,it)) }
        assertNull(c.read(1,pack.id,keys.last()))
        c.activate(2,pack.id);c.warm(1,pack,keys)
        assertNull(c.read(2,pack.id,keys[0]))
        val smaller=ReadyPcmCache(10)
        smaller.activate(1,pack.id);smaller.warm(1,pack,keys)
        assertNull(smaller.read(1,pack.id,keys[0]))
    }
    @Test fun mutatedWavIsRejectedWithoutChangingPack() = temporary { dir ->
        val source=synthetic(dir)
        val privateRoot=File(dir,"packs")
        val pack=ReadyDubbingPack.install(source,privateRoot)
        val corrupted=File(dir,"altered.zip")
        ZipFile(source).use { old ->
            ZipOutputStream(corrupted.outputStream()).use { new ->
                var done=false
                old.entries().asSequence().forEach { e ->
                    new.putNextEntry(ZipEntry(e.name))
                    val b=old.getInputStream(e).use { it.readBytes() }
                    if(!done && e.name.startsWith("playback-wav/")) { b[b.lastIndex]=(b.last().toInt() xor 1).toByte();done=true }
                    new.write(b);new.closeEntry()
                }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { ReadyDubbingPack.install(corrupted,privateRoot) }
        assertEquals(listOf(pack.id),privateRoot.list().orEmpty().toList())
        assertTrue(pack.pcm(pack.cues.first().render).isNotEmpty())
    }
    @Test fun toleranceFailsClosedAndEpochBlocksStaleFrames() {
        val s="Long enough dialogue about a place"
        val cues=listOf(
            ReadyCue("a",s,"TR","s",1,"Lucia","voice","1",null,listOf("b","c","d","e")),
            ReadyCue("b","OK","TR","s",2,"Lucia","voice","2","a",emptyList()),
            ReadyCue("c","Again","TR","s",3,"Lucia","voice","3","b",emptyList()),
            ReadyCue("d","This one","TR","s",4,"Lucia","voice","4","c",emptyList()),
            ReadyCue("e","Final","TR","s",5,"Lucia","voice","5","d",emptyList()))
        val r=ReadyDubbingResolver(cues)
        assertEquals(ReadyResolution.Miss,r.resolve("0K",1,1,"s"))
        assertEquals(ReadyResolution.Ambiguous,r.resolve("OK",1,1))
        assertEquals(ReadyResolution.Miss,r.resolve(s.replace("place","plaxe"),1,1))
        assertEquals(listOf("2","3","4"),(r.resolve(s.replace("place","plaxe"),1,1,"s") as ReadyResolution.Hit).prefetch)
        assertTrue(r.commit(1,1));assertEquals(ReadyResolution.AlreadyPlayed,r.resolve(s,1,1,"s"))
        assertEquals(ReadyResolution.Ambiguous,r.resolve("OK",1,2,"s"))
        assertTrue(r.resolve("OK",1,2,"s",anchor="a") is ReadyResolution.Hit);assertTrue(r.commit(1,2))
        assertEquals(ReadyResolution.Ambiguous,r.resolve("Again",1,3,"s",anchor="a"))
        assertTrue(r.resolve("Again",1,3,"s",anchor="b") is ReadyResolution.Hit);assertTrue(r.commit(1,3))
        assertTrue(r.resolve(s,2,1,"s") is ReadyResolution.Hit)
        assertEquals(ReadyResolution.AlreadyPlayed,r.resolve(s,1,4,"s"))
    }
}
