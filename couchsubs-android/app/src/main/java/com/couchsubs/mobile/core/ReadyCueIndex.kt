// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

internal interface ReadyCueIndex : AutoCloseable {
    fun exact(normalized: String): List<ReadyCue>
    fun nearby(normalized: String, scene: String): List<ReadyCue>
    companion object {
        const val LIMIT = 64
        const val BOUND = LIMIT + 1
        const val SCHEMA = "CREATE TABLE cue_lookup(slot INTEGER PRIMARY KEY,norm TEXT NOT NULL,scene TEXT NOT NULL,len INTEGER NOT NULL,head TEXT NOT NULL,tail TEXT NOT NULL)"
        const val INSERT = "INSERT INTO cue_lookup VALUES(?,?,?,?,?,?)"
        val INDEXES = listOf("CREATE INDEX lookup_exact ON cue_lookup(norm)", "CREATE INDEX lookup_head ON cue_lookup(scene,head,len)", "CREATE INDEX lookup_tail ON cue_lookup(scene,tail,len)")
        const val EXACT = "SELECT slot FROM cue_lookup WHERE norm=? LIMIT $BOUND"
        const val HEAD = "SELECT slot FROM cue_lookup WHERE scene=? AND head=? AND len BETWEEN ? AND ? LIMIT $BOUND"
        const val TAIL = "SELECT slot FROM cue_lookup WHERE scene=? AND tail=? AND len BETWEEN ? AND ? LIMIT $BOUND"
    }
}

/** Shared production candidate selection; runners only supply a SQLite row reader. */
internal class ReadyCueSqlSearch(private val rows: (String, Array<String>) -> List<ReadyCue>) {
    fun exact(normalized: String) = rows(ReadyCueIndex.EXACT, arrayOf(normalized))

    fun nearby(normalized: String, scene: String): List<ReadyCue> {
        if (normalized.length < 18) return emptyList()
        val lo = (normalized.length - 1).toString()
        val hi = (normalized.length + 1).toString()
        // At least one disjoint boundary survives one insertion/deletion/substitution.
        val head = rows(ReadyCueIndex.HEAD, arrayOf(scene, normalized.take(8), lo, hi))
        if (head.size >= ReadyCueIndex.BOUND) return head
        return (head + rows(ReadyCueIndex.TAIL, arrayOf(scene, normalized.takeLast(8), lo, hi)))
            .distinctBy { it.id }.take(ReadyCueIndex.BOUND)
    }
}
