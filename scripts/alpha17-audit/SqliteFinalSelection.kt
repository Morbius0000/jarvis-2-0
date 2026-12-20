// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.random.Random

private class JdbcReadyCueIndex(cues: List<ReadyCue>) : ReadyCueIndex {
    private val db = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val search = ReadyCueSqlSearch { sql, args ->
        db.prepareStatement(sql).use { query ->
            for ((i, arg) in args.withIndex()) query.setString(i + 1, arg)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(cues[rows.getInt(1)]) } }
        }
    }
    init {
        db.createStatement().use { it.execute(ReadyCueIndex.SCHEMA) }
        db.autoCommit = false
        db.prepareStatement(ReadyCueIndex.INSERT).use { insert ->
            for ((i, cue) in cues.withIndex()) {
                val text = ReadyDubbingResolver.normalize(cue.english)
                insert.setInt(1,i); insert.setString(2,text); insert.setString(3,cue.scene)
                insert.setInt(4,text.length); insert.setString(5,text.take(8)); insert.setString(6,text.takeLast(8))
                insert.addBatch()
            }
            insert.executeBatch()
        }
        db.createStatement().use { stmt -> ReadyCueIndex.INDEXES.forEach { stmt.execute(it) } }
        db.commit()
    }
    override fun exact(normalized: String) = search.exact(normalized)
    override fun nearby(normalized: String, scene: String) = search.nearby(normalized, scene)
    override fun close() = db.close()
}

fun main(args: Array<String>) {
    val cues = (0 until 50_000).map { n ->
        ReadyCue("cue$n", "Chapter ${n.toString().padStart(5,'0')} turn the handle slowly and lock gate $n",
            "Sentetik", "scene${n / 20}", n, if (n % 2 == 0) "Ada" else "Mira",
            if (n % 2 == 0) "synthetic-a" else "synthetic-b", "wave$n", null, emptyList())
    }
    JdbcReadyCueIndex(cues).use { index ->
        val oracle = ReadyDubbingResolver(cues,index)
        var verifiedExact = 0
        var verifiedFuzzy = 0
        var refusedWrongSpeaker = 0
        for (cue in cues.shuffled(Random(1704)).take(2500)) {
            fun hit(r: ReadyResolution, fuzzy: Boolean) {
                check(r is ReadyResolution.Hit && r.cue.id == cue.id && r.cue.character == cue.character &&
                    r.cue.voiceId == cue.voiceId && r.cue.order == cue.order && r.cue.render == cue.render && r.fuzzy == fuzzy)
            }
            hit(oracle.resolve(cue.english,1,1,cue.scene,cue.character),false)
            verifiedExact++
            val typo = when (cue.order % 3) {
                0 -> "x" + cue.english                   // head changed
                1 -> cue.english.dropLast(1)             // tail changed
                else -> cue.english.replace("slowly", "slowky")
            }
            // Multiple real one-edit neighbors are deliberately not played.
            val result = oracle.resolve(typo,1,1,cue.scene,cue.character)
            if (result is ReadyResolution.Hit) { hit(result,true); verifiedFuzzy++ }
            else check(result === ReadyResolution.Ambiguous)
            check(oracle.resolve(cue.english,1,1,cue.scene,"wrong") === ReadyResolution.Ambiguous)
            refusedWrongSpeaker++
        }
        check(verifiedFuzzy >= 1500)
        println("synthetic_rows=${cues.size} exact_correct=$verifiedExact fuzzy_correct=$verifiedFuzzy fuzzy_abstained=${2500-verifiedFuzzy} wrong_speaker_rejected=$refusedWrongSpeaker")
    }
    if (args.size == 1) {
        val root = Files.createTempDirectory("audit-ready-pack").toFile()
        try {
            val pack = ReadyDubbingPack.install(File(args[0]),root)
            JdbcReadyCueIndex(pack.cues).use { index ->
                val resolver = ReadyDubbingResolver(pack.cues,index)
                for ((i,cue) in pack.cues.withIndex()) {
                    val generation=i.toLong()+1
                    val hit = resolver.resolve(cue.english,generation,1,cue.scene,cue.character,trustedOrder=cue.order)
                    check(hit is ReadyResolution.Hit && hit.cue.id==cue.id && hit.cue.render==cue.render)
                    check(pack.pcm(cue.render).size==pack.assets.getValue(cue.render).samples*2)
                    check(resolver.commit(generation,1))
                    check(resolver.resolve(cue.english,generation,1,cue.scene,cue.character,trustedOrder=cue.order)
                        === ReadyResolution.AlreadyPlayed)
                }
                println("private_pack_final_selection=${pack.cues.size}/${pack.cues.size} (trusted scene and order); wav_assets=${pack.assets.size}; duplicate_admissions=0")
            }
        } finally { root.deleteRecursively() }
    }
}
