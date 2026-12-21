package com.couchsubs.mobile.core

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.zip.ZipFile

internal data class ReadyCue(
    val id: String, val english: String, val turkish: String, val scene: String,
    val order: Int, val character: String, val voiceId: String, val render: String,
    val predecessor: String?, val next: List<String>
) {
    val hasWav get() = render.isNotEmpty()
}
internal data class ReadyAsset(val sha: String, val byteCount: Int, val rate: Int, val samples: Int)
internal sealed interface ReadyResolution {
    data class Hit(val cue: ReadyCue, val prefetch: List<String>, val fuzzy: Boolean = false) : ReadyResolution
    data object Miss : ReadyResolution
    data object Ambiguous : ReadyResolution
    data object AlreadyPlayed : ReadyResolution
    fun allowsLiveFallback(explicitHybridPlayback:Boolean):Boolean =
        explicitHybridPlayback && this === Miss
}

/** Isolated from the live voice archive. An invalid import never replaces the current pack. */
internal class ReadyDubbingPack private constructor(
    val id: String, val title: String, val cues: List<ReadyCue>, val assets: Map<String, ReadyAsset>,
    private val dir: File?,
    private val sources: Map<String, Pair<ReadyDubbingPack, String>> = emptyMap(),
) {
    fun pcm(render: String): ByteArray {
        sources[render]?.let { (pack, key) -> return pack.pcm(key) }
        val a = assets.getValue(render)
        val b = readLocal(File(checkNotNull(dir), "${a.sha}.wav"),a.byteCount)
        require(b.size == a.byteCount && sha(b)==a.sha) { "Local WAV integrity" }
        return pcmPayload(b, a)
    }
    companion object {
        private const val limit = 4 * 1024 * 1024
        private const val manifestLimit = 24 * 1024 * 1024
        private const val archiveLimit = 128L * 1024 * 1024
        private val shaPattern = Regex("[0-9a-f]{64}")
        private val safePath = Regex("[A-Za-z0-9_. /-]{1,180}")
        private val wavPath = Regex("playback-wav/[A-Za-z0-9_.-]+\\.wav")
        private fun safe(n: String) = safePath.matches(n) && n.split('/').none { it.isEmpty() || it=="." || it==".." }
        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun readBounded(i: InputStream, max: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = i.read(buf)
                if (n < 0) return out.toByteArray()
                require(out.size() <= max - n) { "Entry too large" }
                out.write(buf,0,n)
            }
        }
        private fun readLocal(file: File,max: Int): ByteArray {
            require(Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS))
            return Files.newInputStream(file.toPath(),LinkOption.NOFOLLOW_LINKS).use { readBounded(it,max) }
        }
        // Scan ordinary PCM RIFF chunks; no decoding, gain or resampling.
        private fun pcmPayload(b: ByteArray, a: ReadyAsset): ByteArray {
            fun ascii(i: Int) = String(b,i,4,Charsets.US_ASCII)
            require(b.size>=44 && ascii(0)=="RIFF" && ascii(8)=="WAVE")
            val v = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            require(v.getInt(4)==b.size-8)
            var offset=12; var fmt=false; var bounds: IntRange?=null
            while(offset <= b.size-8) {
                val len=v.getInt(offset+4); val start=offset+8
                require(len>=0 && len<=b.size-start)
                when(ascii(offset)) {
                    "fmt " -> {
                        require(!fmt && len>=16 && v.getShort(start).toInt()==1 && v.getShort(start+2).toInt()==1)
                        require(v.getInt(start+4)==a.rate && v.getInt(start+8)==a.rate*2 &&
                            v.getShort(start+12).toInt()==2 && v.getShort(start+14).toInt()==16)
                        fmt=true
                    }
                    "data" -> { require(bounds==null && len==a.samples*2); bounds=start until start+len }
                }
                offset=start+len+(len and 1)
            }
            require(fmt && bounds!=null && offset==b.size)
            return b.copyOfRange(bounds.first,bounds.last+1)
        }
        private data class PackIndex(val id:String,val title:String,val cues:List<ReadyCue>,val assets:Map<String,ReadyAsset>)
        private fun parseIndex(manifest: ByteArray, readWav:(String,ReadyAsset)->ByteArray):PackIndex {
            val m = JSONObject(manifest.toString(Charsets.UTF_8))
            val modern = m.getString("schema") == "jarvis.ready-dubbing.2"
            require(modern || m.getString("schema") in setOf("jarvis.gta-vi.prologue.dub.1","jarvis.ready-dubbing.1"))
            val id=sha(manifest); val assets=m.getJSONObject("assets"); val rows=m.getJSONArray("cues")
            require(assets.length() in (if (modern) 0 else 1)..1024 &&
                rows.length() in maxOf(1, assets.length())..(if (modern) 50_000 else 10_000))
            val zAssets=assets.keys().asSequence().associateWith { k ->
                val a=assets.getJSONObject(k); val w=a.getJSONObject("playback_wav")
                val f=ReadyAsset(w.getString("sha256"),w.getInt("length_bytes"),w.getInt("sample_rate_hz"),w.getInt("sample_count"))
                val path=w.getString("path")
                require(wavPath.matches(path) && shaPattern.matches(f.sha) &&
                    f.byteCount in 44..limit && f.rate in setOf(16000,22050,24000,32000,44100,48000) && f.samples in 1..limit/2)
                val b=readWav(path,f)
                require(b.size==f.byteCount && sha(b)==f.sha); pcmPayload(b,f)
                f
            }
            val cues=(0 until rows.length()).map { i ->
                val r=rows.getJSONObject(i)
                val render = if (modern && r.isNull("render_ref")) "" else r.getString("render_ref")
                if (render.isNotEmpty() || !modern) {
                    val a=assets.getJSONObject(render)
                    require(r.getString("voice_id")==a.getString("voice_id") &&
                        r.getString("turkish")==a.getString("spoken_turkish") &&
                        r.getJSONObject("wav").getString("sha256")==zAssets.getValue(render).sha &&
                        r.getJSONObject("wav").getString("path")==a.getJSONObject("playback_wav").getString("path"))
                } else {
                    require(r.isNull("render_ref") && r.isNull("wav"))
                    require(r.getString("turkish").isNotBlank() && r.getString("voice_id").isNotBlank())
                }
                if (modern) require(r.getString("english_original").length in 1..512 &&
                    r.getString("turkish").length in 1..1024 && r.getString("line_id").length in 1..160 &&
                    r.getString("character").length in 1..120 && r.getString("scene").length in 1..160)
                require(ReadyDubbingResolver.normalize(r.getString("english_original"))==r.getString("ocr_key"))
                val next=r.getJSONArray("prefetch_candidates")
                require(next.length()<=16)
                ReadyCue(r.getString("line_id"),r.getString("english_original"),r.getString("turkish"),
                    r.getString("scene"),r.getInt("source_order"),r.getString("character"),r.getString("voice_id"),
                    render, if (r.isNull("predecessor_id")) null else r.getString("predecessor_id"),
                    (0 until next.length()).map(next::getString))
            }
            require(cues.all { it.id.isNotBlank() && it.scene.isNotBlank() && it.character.isNotBlank() && it.order>=0 })
            require(cues.filter { it.hasWav }.map { it.render }.toSet()==zAssets.keys)
            ReadyDubbingResolver(cues)
            return PackIndex(id,m.optString("title",if (m.getString("schema")=="jarvis.gta-vi.prologue.dub.1") "GTA VI Prologue" else "Hazır dublaj"),cues,zAssets)
        }
        /** Reopens a previously verified, app-private install; never rewrites or repairs it. */
        fun openInstalled(isolatedRoot: File, id: String): ReadyDubbingPack {
            require(shaPattern.matches(id))
            require(Files.isDirectory(isolatedRoot.toPath(),LinkOption.NOFOLLOW_LINKS))
            val dest=File(isolatedRoot,id)
            require(Files.isDirectory(dest.toPath(),LinkOption.NOFOLLOW_LINKS))
            val manifest=readLocal(File(dest,"manifest.json"),manifestLimit)
            require(sha(manifest)==id)
            val index=parseIndex(manifest) { _,a -> readLocal(File(dest,"${a.sha}.wav"),a.byteCount) }
            return ReadyDubbingPack(index.id,index.title,index.cues,index.assets,dest)
        }
        const val MAX_GROUP_PACKS = 8
        private const val maxGroupCues = 50_000
        private const val maxGroupWavBytes = 256L * 1024 * 1024

        /** Read-only virtual pack. Save only member IDs; installed packs stay immutable. */
        fun openGroup(isolatedRoot: File, ids: List<String>): ReadyDubbingPack {
            require(ids.size in 1..MAX_GROUP_PACKS && ids.distinct().size == ids.size)
            val members = mutableListOf<ReadyDubbingPack>()
            var cueCount = 0
            var wavBytes = 0L
            for (id in ids.sorted()) {
                val pack = openInstalled(isolatedRoot, id)
                cueCount += pack.cues.size
                wavBytes += pack.assets.values.sumOf { it.byteCount.toLong() }
                require(cueCount <= maxGroupCues && wavBytes <= maxGroupWavBytes) { "Group size limit" }
                members += pack
            }
            if (members.size == 1) return members.single()
            val profiles = mutableMapOf<String, Set<String>>()
            val sources = linkedMapOf<String, Pair<ReadyDubbingPack, String>>()
            val assets = linkedMapOf<String, ReadyAsset>()
            val cues = members.flatMap { pack ->
                // A repeated character label may refer to another game, hence it cannot safely
                // change to a different approved voice within the same active group.
                pack.cues.groupBy { ReadyDubbingResolver.normalize(it.character) }.forEach { (speaker, rows) ->
                    val voices = rows.map { it.voiceId }.toSet()
                    val prior = profiles.putIfAbsent(speaker, voices)
                    require(prior == null || prior == voices) { "Conflicting character voice in group" }
                }
                fun scoped(key: String) = "${pack.id}:$key"
                pack.assets.forEach { (key, asset) ->
                    assets[scoped(key)] = asset
                    sources[scoped(key)] = pack to key
                }
                val idsInPack = pack.cues.mapTo(hashSetOf()) { it.id }
                pack.cues.map { cue ->
                    cue.copy(id = scoped(cue.id), scene = scoped(cue.scene),
                        render = if (cue.hasWav) scoped(cue.render) else "",
                        predecessor = cue.predecessor?.takeIf(idsInPack::contains)?.let(::scoped),
                        next = cue.next.filter(idsInPack::contains).map(::scoped))
                }
            }
            val identity = sha(("ready-catalog-v1:" + members.joinToString(":") { it.id }).toByteArray(Charsets.US_ASCII))
            return ReadyDubbingPack(identity, members.joinToString(" + ") { it.title }, cues, assets, null, sources)
        }

        fun install(archive: File, root: File): ReadyDubbingPack {
            require(archive.isFile && archive.length() in 1..archiveLimit)
            root.mkdirs(); require(Files.isDirectory(root.toPath(),LinkOption.NOFOLLOW_LINKS))
            val staging = Files.createTempDirectory(root.toPath(), ".ready-").toFile()
            try {
                ZipFile(archive).use { zip ->
                    val entries = zip.entries().asSequence().toList()
                    require(entries.size in 1..2048 && entries.map { it.name }.distinct().size==entries.size)
                    require(entries.all { !it.isDirectory && safe(it.name) && it.size in 0..archiveLimit })
                    require(entries.sumOf { it.size } <= archiveLimit)
                    fun member(n: String,max: Int) = zip.getEntry(n).also { require(it!=null && it.size<=max) }
                        .let { zip.getInputStream(it).use { s -> readBounded(s,max) } }
                    val manifest = member("manifest.json",manifestLimit)
                    val index=parseIndex(manifest) { path,asset ->
                        member(path,asset.byteCount).also { File(staging,"${asset.sha}.wav").writeBytes(it) }
                    }
                    val dest=File(root,index.id)
                    if(Files.exists(dest.toPath(),LinkOption.NOFOLLOW_LINKS))return openInstalled(root,index.id)
                    File(staging,"manifest.json").writeBytes(manifest)
                    Files.move(staging.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE)
                    return ReadyDubbingPack(index.id,index.title,index.cues,index.assets,dest)
                }
            } finally { staging.deleteRecursively() }
        }
    }
}

internal class ReadyDubbingResolver(cues: List<ReadyCue>, private val index: ReadyCueIndex? = null) {
    private val ids=cues.associateBy { it.id }
    private val text=if (index==null) cues.groupBy { normalize(it.english) } else null
    private fun exact(k: String) = index?.exact(k) ?: text?.get(k).orEmpty()
    private var epoch=Long.MIN_VALUE
    private var committed=Long.MIN_VALUE
    private var committedTurn=-1
    init {
        require(cues.isNotEmpty() && cues.size==ids.size && cues.none { normalize(it.english).isBlank() })
        require(cues.map { it.scene to it.order }.distinct().size==cues.size)
    }
    /** Advance even before the first OCR frame after a seek or scene reset. */
    @Synchronized fun activate(generation: Long) {
        if(generation<=epoch)return
        epoch=generation;committed=Long.MIN_VALUE;committedTurn=-1
    }

    // Caller must serialize resolve/admit/commit; epochs strictly increase on session invalidation.
    @Synchronized fun resolve(english: String, generation: Long, appearance: Long, scene: String?=null,
        speaker: String?=null, anchor: String?=null, trustedOrder: Int?=null, turn: Int=0): ReadyResolution {
        if(generation<epoch)return ReadyResolution.AlreadyPlayed
        require(appearance>=0 && turn in 0..31)
        activate(generation)
        if(appearance<committed || (appearance==committed && turn<=committedTurn))return ReadyResolution.AlreadyPlayed
        val k=normalize(english.take(512))
        val exact=exact(k)
        if (exact.size > ReadyCueIndex.LIMIT) return ReadyResolution.Ambiguous
        val explicit = speaker?.let(::normalize)
        val knownExact = if (explicit == null) exact else exact.filter { normalize(it.character) == explicit }
        if (exact.isNotEmpty() && knownExact.isEmpty()) return ReadyResolution.Ambiguous
        var candidates=knownExact
        if((candidates.size>1 || trustedOrder!=null) && (scene==null || (anchor==null && trustedOrder==null)))return ReadyResolution.Ambiguous
        if(candidates.isEmpty() && trustedOrder!=null)return ReadyResolution.Ambiguous
        if(candidates.isEmpty() && scene!=null && k.length>=18 && k.count { it==' ' }>=3){
            val nearby=index?.nearby(k,scene)
            if (nearby != null && nearby.size > ReadyCueIndex.LIMIT) return ReadyResolution.Ambiguous
            candidates=if (nearby != null) nearby.filter { oneEdit(k,normalize(it.english)) }.take(2)
            else text.orEmpty().asSequence().filter { (t,_) -> oneEdit(k,t) }
                .flatMap { it.value.asSequence().filter { row -> row.scene == scene } }.take(2).toList()
            if (candidates.size > 1 ||
                candidates.singleOrNull()?.let { exact(normalize(it.english)).size != 1 } == true)
                return ReadyResolution.Ambiguous
        }
        if(candidates.isEmpty())return ReadyResolution.Miss

        candidates=candidates.filter { (scene==null || it.scene==scene) &&
            (speaker==null || normalize(it.character)==normalize(speaker)) }
        val previous=anchor?.let(ids::get)
        if(previous!=null && scene!=null && previous.scene!=scene)return ReadyResolution.Ambiguous
        if(previous!=null && scene!=null)candidates=candidates.filter { it.order>previous.order }
        if(trustedOrder!=null)candidates=candidates.filter { it.order==trustedOrder }
        else if(knownExact.size>1) {
            if(previous!=null && previous.scene==scene){
                // Only exact duplicates: one observed predecessor or one missing link.
                // If both paths yield possible rows, abstain; a closer guess is unsafe.
                candidates=candidates.filter { cue ->
                    val skipped=cue.predecessor?.let(ids::get)
                    cue.predecessor==previous.id || (skipped!=null && skipped.scene==scene &&
                        skipped.order>previous.order && skipped.order<cue.order && skipped.predecessor==previous.id)
                }
            } else return ReadyResolution.Ambiguous
        }
        val row=candidates.singleOrNull() ?: return ReadyResolution.Ambiguous
        if (trustedOrder == null && explicit == null && isGeneric(k) &&
            (previous == null || previous.scene != row.scene || row.predecessor != previous.id))
            return ReadyResolution.Ambiguous
        return ReadyResolution.Hit(row,row.next.mapNotNull { ids[it]?.takeIf { n -> n.scene==row.scene && n.hasWav }?.render }
            .filter { it!=row.render }.distinct().take(3), fuzzy = exact.isEmpty())
    }
    @Synchronized fun commit(generation: Long,appearance: Long,turn:Int=0): Boolean {
        require(appearance>=0 && turn in 0..31)
        if(generation!=epoch || appearance<committed || (appearance==committed && turn<=committedTurn))return false
        committed=appearance;committedTurn=turn;return true
    }
    companion object {
        fun isGeneric(key: String) = key.length < 10 || !key.contains(' ')
        private val separators=Regex("[^\\p{L}\\p{N}]+")
        fun normalize(value:String)=Normalizer.normalize(value,Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .replace("'","").replace("’","").replace(separators," ").trim()
        private fun oneEdit(a:String,b:String):Boolean {
            if(kotlin.math.abs(a.length-b.length)>1)return false
            val (s,l)=if(a.length<=b.length)a to b else b to a
            val i=s.indices.firstOrNull { s[it]!=l[it] } ?: s.length
            if(i==s.length)return true
            return if(s.length==l.length)s.regionMatches(i+1,l,i+1,s.length-i-1)
                else s.regionMatches(i,l,i+1,s.length-i)
        }
    }
}

/** Let callers invoke warm() off the capture/playback thread. It never synthesizes or plays audio. */
internal class ReadyPcmCache(private val maxBytes: Int = 2 * 1024 * 1024) {
    private var epoch=Long.MIN_VALUE
    private var packId: String?=null
    private var request=0L
    private var entries: Map<String,ByteArray> = emptyMap()
    init { require(maxBytes in 1..2*1024*1024) }
    @Synchronized fun activate(generation:Long, id:String?) {
        if(generation<epoch || (generation==epoch && packId==id))return
        require(generation>epoch) { "Pack/scene reset requires a newer epoch" }
        request++;epoch=generation;packId=id;entries=emptyMap()
    }
    @Synchronized fun read(generation:Long,id:String,render:String):ByteArray? =
        if(epoch==generation && packId==id) entries[render]?.copyOf() else null
    fun warm(generation:Long,pack:ReadyDubbingPack,predictions:List<String>,load:(String)->ByteArray=pack::pcm){
        val previous: Map<String, ByteArray>
        val ticket = synchronized(this) {
            if (epoch != generation || packId != pack.id) return
            previous = if (Alpha20.preload) entries else emptyMap()
            entries = emptyMap()
            ++request
        }
        val loaded=linkedMapOf<String,ByteArray>()
        var remaining=maxBytes
        for(key in predictions.distinct().take(3)){
            if(synchronized(this){ticket!=request})return
            val a=pack.assets[key] ?: continue
            if(a.samples > remaining/2)continue
            val pcm=try { previous[key] ?: load(key) } catch (_:Exception){continue}
            if(pcm.size==a.samples*2 && pcm.size<=remaining){loaded[key]=pcm;remaining-=pcm.size}
        }
        synchronized(this) {
            if(ticket==request && generation==epoch && pack.id==packId)entries=loaded
        }
    }
}
