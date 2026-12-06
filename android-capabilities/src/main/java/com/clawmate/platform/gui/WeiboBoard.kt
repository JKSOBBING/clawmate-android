package com.clawmate.platform.gui

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId

internal const val WEIBO_PACKAGE = "com.sina.weibo"
internal const val WEIBO_BOARD_SIZE = 50
internal const val MAX_RANKED_COLLECTION_ENTRIES = 50

@Serializable
internal data class WeiboTopic(val title: String, val rank: Int? = null, val heat: String = "") {
    fun display(): String = (rank?.let { "$it. " } ?: "未标名次 · ") + title +
        if (heat.isEmpty()) "" else " · $heat"
}

@Serializable
internal data class WeiboLead(val title: String, val excerpt: String)

@Serializable
internal data class WeiboSnapshot(
    val date: String,
    val timezone: String,
    val entries: List<WeiboTopic>,
    val complete: Boolean,
    val endReason: String,
    val lead: WeiboLead? = null,
)

internal class WeiboBoardAccumulator(private val lastRank: Int = WEIBO_BOARD_SIZE) {
    private val topics = linkedMapOf<String, WeiboTopic>()
    private val titlesByRank = mutableMapOf<Int, String>()
    private val disputed = mutableSetOf<Int>()
    val size: Int get() = topics.size
    val reachedLastRank: Boolean get() = lastRank in titlesByRank
    val confirmedRanks: Set<Int> get() = titlesByRank.keys - disputed
    val complete: Boolean get() = disputed.isEmpty() && (1..lastRank).all(titlesByRank::containsKey)

    fun append(rows: List<WeiboTopic>): Boolean {
        val before = topics.values.toList()
        for (row in rows) {
            if (topics.size >= 100 && row.title !in topics) break
            val rank = row.rank
            if (rank != null) {
                val previous = titlesByRank.putIfAbsent(rank, row.title)
                if (previous != null && previous != row.title) disputed += rank
                val oldRank = topics[row.title]?.rank
                if (oldRank != null && oldRank != rank) { disputed += oldRank; disputed += rank }
            }
            val existing = topics[row.title]
            topics[row.title] = if (existing == null) row else existing.copy(
                rank = existing.rank ?: rank,
                heat = existing.heat.ifEmpty { row.heat },
            )
            if (rank == lastRank) break
        }
        return before != topics.values.toList()
    }

    fun entries(): List<WeiboTopic> = topics.values.map { if (it.rank in disputed) it.copy(rank = null) else it }
}

/** Organizes structured rows when a read node declares the end of a ranked list. */
internal class RankedCollectionRows(private val lastRank: Int, maxEntries: Int) {
    val limit = maxEntries.coerceAtMost(lastRank)
    private val rows = WeiboBoardAccumulator(lastRank)
    val size: Int get() = rows.size
    val reachedLastRank: Boolean get() = rows.reachedLastRank
    val confirmedRanks: Set<Int> get() = rows.confirmedRanks
    val finished: Boolean get() = size >= limit || rows.complete

    fun append(entries: List<CollectionEntry>): Boolean = rows.append(entries.mapNotNull { entry ->
        val title = entry.fields.text("title").ifEmpty { entry.text }
        val rank = entry.rank
        if (rank != null) rank.takeIf { it in 1..lastRank }?.let { WeiboTopic(title, it, entry.heat) } else {
            val numbered = NUMBERED_TITLE.matchEntire(title) ?: return@mapNotNull null
            val parsed = numbered.groupValues[1].toInt().takeIf { it in 1..lastRank } ?: return@mapNotNull null
            WeiboTopic(numbered.groupValues[2], parsed, entry.heat)
        }
    })

    fun record(base: GuiCollection, pages: Int): GuiCollection {
        val entries = rows.entries().sortedBy { it.rank ?: Int.MAX_VALUE }.take(limit)
        check(entries.isNotEmpty()) { "未读到可核实的排名" }
        val complete = limit == lastRank && rows.complete
        val items = entries.map { entry -> buildJsonObject {
            entry.rank?.let { put("rank", it) }
            put("title", entry.title)
            if (entry.heat.isNotEmpty()) put("heat", entry.heat)
        } }
        val record = base.copy(lines = entries.map(WeiboTopic::display), partial = !complete, pages = pages, items = items)
        if (base.sourcePackage != WEIBO_PACKAGE || lastRank != WEIBO_BOARD_SIZE) return record
        val zone = ZoneId.systemDefault()
        val day = Instant.ofEpochMilli(base.capturedAt).atZone(zone).toLocalDate()
        val coverage = if (complete) "已核实完整榜单" else "仅包含已核实条目"
        return record.copy(sourceLabel = "微博实时热搜", weibo = WeiboSnapshot(day.toString(), zone.id, entries, complete, coverage))
    }

    companion object {
        private val NUMBERED_TITLE = Regex("^(?:第\\s*)?([1-9]\\d?)\\s*(?:名\\s*[:：]?|[.、．:：])\\s*(.+)$")

    }
}
