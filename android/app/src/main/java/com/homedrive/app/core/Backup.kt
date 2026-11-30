package com.homedrive.app.core

import java.time.Instant
import java.time.ZoneId

/** A photo or video on the phone, as the backup sees it. */
data class MediaItem(
    val id: Long,
    val name: String,
    val size: Long,
    val dateTakenMs: Long, // 0 if unknown
    val dateAddedSec: Long,
    val isVideo: Boolean,
)

/**
 * Where backed-up photos go, and how the backup keeps its place.
 *
 * Photos are backed up oldest first, in the order the phone added them
 * (date added, then id). After each upload the backup remembers that photo as
 * its place, so it carries on from there next time, even after being stopped.
 * A photo is never skipped because an upload failed: the backup stops and
 * tries again later.
 */
object BackupRules {
    const val ROOT = "Camera Uploads"

    /** "Camera Uploads/2026-11": one folder per month the photo was taken. */
    fun folderFor(item: MediaItem, zone: ZoneId = ZoneId.systemDefault()): String {
        val ms = if (item.dateTakenMs > 0) item.dateTakenMs else item.dateAddedSec * 1000
        val date = Instant.ofEpochMilli(ms).atZone(zone)
        return "%s/%04d-%02d".format(ROOT, date.year, date.monthValue)
    }

    data class Place(val dateAdded: Long, val id: Long) {
        fun isBefore(item: MediaItem): Boolean =
            item.dateAddedSec > dateAdded || (item.dateAddedSec == dateAdded && item.id > id)

        fun encode(): String = "$dateAdded:$id"

        companion object {
            val START = Place(0, 0)

            fun decode(s: String?): Place {
                val parts = (s ?: "").split(':')
                if (parts.size != 2) return START
                return Place(parts[0].toLongOrNull() ?: 0, parts[1].toLongOrNull() ?: 0)
            }

            /** The place for "only photos from now on". */
            fun now(nowSec: Long) = Place(nowSec, Long.MAX_VALUE)
        }
    }

    /** What's left to back up, in order. */
    fun pending(items: List<MediaItem>, place: Place): List<MediaItem> =
        items.filter { place.isBefore(it) && it.size > 0 }.sortedWith(compareBy({ it.dateAddedSec }, { it.id }))

    /** Already on HomeDrive: a file with the same name and size in its folder (say, after reinstalling the app). */
    fun alreadyThere(item: MediaItem, folderSizes: Map<String, Long>): Boolean = folderSizes[item.name] == item.size

    /** A name HomeDrive can store. */
    fun cleanName(name: String, id: Long): String = cleanFileName(name, "photo-$id")
}

/**
 * A file name HomeDrive can store: no slashes or control characters, and at
 * most 200 bytes (long names are shortened, keeping the extension).
 */
fun cleanFileName(name: String, fallback: String): String {
    val n = name.filter { it >= ' ' && it != '\u007f' }.replace('/', '_').replace('\\', '_').trim()
    if (n.isEmpty() || n == "." || n == "..") return fallback
    return fitBytes(n, 200).ifEmpty { fallback }
}

private fun fitBytes(s: String, max: Int): String {
    if (s.toByteArray(Charsets.UTF_8).size <= max) return s
    val dot = s.lastIndexOf('.')
    val ext = if (dot > 0 && s.length - dot <= 16) s.substring(dot) else ""
    val base = s.substring(0, s.length - ext.length)
    val budget = max - ext.toByteArray(Charsets.UTF_8).size
    val sb = StringBuilder()
    var used = 0
    var i = 0
    while (i < base.length) {
        val cp = base.codePointAt(i)
        val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
        if (used + bytes > budget) break
        sb.appendCodePoint(cp)
        used += bytes
        i += Character.charCount(cp)
    }
    return sb.toString().trimEnd() + ext
}

/** "1.5 MB" (the way HomeDrive shows sizes everywhere). */
fun formatSize(bytes: Long): String {
    if (bytes < 1000) return if (bytes == 1L) "1 byte" else "$bytes bytes"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = bytes / 1000.0
    var i = 0
    while (v >= 1000 && i < units.size - 1) {
        v /= 1000
        i++
    }
    return if (v < 10) "%.1f %s".format(v, units[i]) else "%.0f %s".format(v, units[i])
}
