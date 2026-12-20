// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** A bounded, delayed preview cache. Transient task-switch frames are never immediately published. */
internal class YoutubePreviewPolicy<T>(
    private val delayMs: Long = 1000L,
    private val maxGapMs: Long = 550L,
) {
    private data class Sample<T>(val time: Long, val image: T)
    private val pending = ArrayDeque<Sample<T>>()
    private var dimensions: Pair<Int,Int>? = null
    private var last = Long.MIN_VALUE
    private var preferLandscape = false
    fun interrupt() {
        pending.clear(); dimensions = null; last = Long.MIN_VALUE
    }
    fun reset(allowPortrait: Boolean = true) {
        interrupt()
        if (allowPortrait) preferLandscape = false
    }
    fun offer(w: Int, h: Int, at: Long, image: T): T? {
        if(w <= 0 || h <= 0 || (preferLandscape && w <= h)) { interrupt(); return null }
        if(dimensions != (w to h) || last == Long.MIN_VALUE || at < last || at - last > maxGapMs) interrupt()
        dimensions = w to h
        last = at
        pending.addLast(Sample(at,image))
        var proven: T? = null
        while(pending.isNotEmpty() && at - pending.first().time >= delayMs) proven = pending.removeFirst().image
        while(pending.size > 8) pending.removeFirst()
        if(proven != null && w > h) preferLandscape = true
        return proven
    }
}

/** Portrait use keeps its own normalized crop: a player can re-layout rather than rotate the pixels. */
internal class YoutubeCropProfiles(initial: CropRegion) {
    private var landscape = initial
    private var portrait = initial
    var isPortrait = false
        private set
    fun geometry(w:Int,h:Int): CropRegion { isPortrait = h > w; return active() }
    fun save(crop:CropRegion, forPortrait:Boolean = isPortrait): CropRegion {
        if(forPortrait) portrait=crop else landscape=crop
        return active()
    }
    fun active(): CropRegion = if(isPortrait) portrait else landscape
}

/** Exact, single-cue fragment completion only. Neither fragment may itself be a known cue. */
internal class YoutubeFragments {
    private data class Fragment(val key:String,val box:TextBox,val at:Long)
    private var pending: Fragment? = null
    fun reset(){ pending=null }

    fun complete(key:String, box:TextBox, at:Long, known:Map<String,Int>, hasPrefix:(String)->Boolean = { prefix -> known.keys.any { it.startsWith("$prefix ") } }): String? {
        val before=pending
        pending=null
        if (key in known) return null
        if (before!=null && at>before.at && at-before.at<=450L &&
            kotlin.math.abs((before.box.top+before.box.bottom)-(box.top+box.bottom))<=.12 &&
            kotlin.math.min(before.box.right,box.right)>kotlin.math.max(before.box.left,box.left)) {
            val joined="${before.key} $key"
            if(known[joined]==1) return joined
        }
        if(key.length>=12 && key.count { it==' ' }>=1 && hasPrefix(key)) {
            pending=if(before?.key==key && at-before.at<=450L) before else Fragment(key,box,at)
        }
        return null
    }
}
