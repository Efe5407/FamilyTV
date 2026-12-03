package com.family.tv.data

import java.io.BufferedReader

object M3uParser {
    private val attr = Regex("""([\w-]+)="([^"]*)"""")

    private fun findTitleComma(line: String): Int {
        var inQuotes = false
        for (i in line.indices) {
            when (line[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) return i
            }
        }
        return -1
    }

    /** Streams line by line, so large (50k+ entry) playlists don't blow up memory. */
    fun parse(reader: BufferedReader): List<Channel> {
        val out = ArrayList<Channel>()
        var name = ""
        var attrs: Map<String, String> = emptyMap()
        var extGrp: String? = null
        var pending = false

        reader.forEachLine { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val comma = findTitleComma(line)
                    val meta = if (comma >= 0) line.substring(0, comma) else line
                    attrs = attr.findAll(meta).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    pending = true
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    extGrp = line.substringAfter(':').trim().takeIf { it.isNotEmpty() }
                }
                line.startsWith("#") -> Unit // #EXTM3U, #EXTVLCOPT, etc.
                pending -> {
                    val group = attrs["group-title"]?.takeIf { it.isNotBlank() }
                        ?: extGrp?.takeIf { it.isNotBlank() }
                        ?: "Uncategorized"
                    out += Channel(
                        name = name.ifBlank { attrs["tvg-name"]?.takeIf { it.isNotBlank() } ?: "Unnamed" },
                        group = group,
                        url = line,
                        logo = attrs["tvg-logo"]?.takeIf { it.isNotBlank() },
                        tvgId = attrs["tvg-id"]?.takeIf { it.isNotBlank() },
                        section = classify(line, group),
                    )
                    pending = false; extGrp = null; attrs = emptyMap()
                }
            }
        }
        return out
    }

    /** Xtream-style URLs contain /movie/ or /series/; otherwise fall back to group-name hints. */
    private fun classify(url: String, group: String): Section {
        val u = url.lowercase(); val g = group.lowercase()
        return when {
            "/series/" in u || "series" in g -> Section.SERIES
            "/movie/" in u || "movie" in g || "vod" in g || "film" in g -> Section.MOVIES
            else -> Section.LIVE
        }
    }
}
