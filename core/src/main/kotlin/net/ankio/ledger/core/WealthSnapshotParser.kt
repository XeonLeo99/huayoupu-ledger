package net.ankio.ledger.core

import kotlin.math.abs

data class ParsedWealthSnapshot(
    val marketValueCents: Long?,
    val dailyDeltaCents: Long?,
    val summary: String,
)

/** Offline parser for fund/wealth portfolio screenshots (total market value + daily profit/loss). */
object WealthSnapshotParser {
    private const val DECIMAL = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?"
    private val marketLabel = Regex("^(?:总金额|持有金额|总资产|基金总资产|理财总资产|最新市值|总市值|当前市值|资产总览)(?:\\s*\\(元\\))?[：:]?$")
    private val inlineMarketLabel = Regex("(?:总金额|持有金额|总资产|基金总资产|理财总资产|最新市值|总市值|当前市值)\\s*[:：]?\\s*((?:¥|人民币)?\\s*$DECIMAL)(?![0-9.,%])")
    private val deltaLabel = Regex("^(?:昨日收益|今日收益|当日收益|日收益|昨日盈亏|今日盈亏|当日盈亏|最新收益)(?:\\s*\\(元\\))?[：:]?$")
    private val inlineDeltaLabel = Regex("(?:昨日收益|今日收益|当日收益|日收益|昨日盈亏|今日盈亏|当日盈亏|最新收益)\\s*[:：]?\\s*([+−-]?\\s*(?:¥|人民币)?\\s*$DECIMAL)(?![0-9.,%])")
    private val plainUnsigned = Regex("^(?:¥|人民币)?\\s*($DECIMAL)$")
    private val plainSigned = Regex("^([+−-]?\\s*(?:¥|人民币)?\\s*$DECIMAL)$")

    fun parse(lines: List<LocalOcrLine>): ParsedWealthSnapshot? {
        if (lines.isEmpty()) return null
        val normalized = lines.map { it.copy(text = normalize(it.text).trim().replace('−', '-')) }.filter { it.text.isNotBlank() }
        val markets = mutableListOf<Long>()
        val deltas = mutableListOf<Long>()

        for (line in normalized) {
            inlineMarketLabel.find(line.text)?.let { match ->
                Money.parseCents(match.groupValues[1])?.takeIf { it >= 0 }?.let(markets::add)
            }
            inlineDeltaLabel.find(line.text)?.let { match ->
                parseSigned(match.groupValues[1])?.takeIf { it != 0L }?.let(deltas::add)
            }
        }

        if (markets.isEmpty()) {
            normalized.filter { marketLabel.matches(it.text) }.forEach { label ->
                nearestValueBelowOrRight(label, normalized, plainUnsigned)
                    ?.let { Money.parseCents(it) }?.takeIf { it >= 0 }?.let(markets::add)
            }
        }
        if (deltas.isEmpty()) {
            normalized.filter { deltaLabel.matches(it.text) }.forEach { label ->
                nearestValueBelowOrRight(label, normalized, plainSigned)
                    ?.let(::parseSigned)?.takeIf { it != 0L }?.let(deltas::add)
            }
        }

        val market = markets.distinct().singleOrNull()
        val delta = deltas.distinct().singleOrNull()
        if (market == null && delta == null) return null
        val summary = listOfNotNull(
            market?.let { "总市值 ¥${Money.format(it)}" },
            delta?.let { "当日盈亏 ${if (it > 0) "+" else "-"}¥${Money.format(abs(it))}" },
        ).joinToString(" · ")
        return ParsedWealthSnapshot(market, delta, summary)
    }

    private fun nearestValueBelowOrRight(
        label: LocalOcrLine,
        all: List<LocalOcrLine>,
        pattern: Regex,
    ): String? {
        val labelHeight = maxOf(24, label.bottom - label.top)
        val labelCenterX = (label.left + label.right) / 2.0
        val labelCenterY = (label.top + label.bottom) / 2.0
        return all.filter { candidate ->
            candidate !== label && pattern.matches(candidate.text) && !candidate.text.contains('%') &&
                (
                    // Directly below label
                    (candidate.top >= label.top && candidate.top - label.bottom <= labelHeight * 3 &&
                        abs((candidate.left + candidate.right) / 2.0 - labelCenterX) <= maxOf(200.0, (label.right - label.left) * 1.8)) ||
                    // Same row to the right
                    (candidate.left >= label.right && abs((candidate.top + candidate.bottom) / 2.0 - labelCenterY) <= labelHeight * 0.9)
                )
        }.minByOrNull { candidate ->
            val dx = (candidate.left + candidate.right) / 2.0 - labelCenterX
            val dy = (candidate.top + candidate.bottom) / 2.0 - labelCenterY
            dx * dx + dy * dy
        }?.text
    }

    private fun parseSigned(raw: String): Long? {
        val text = raw.trim().replace('−', '-')
        if (text.contains('%')) return null
        val negative = text.startsWith("-")
        val cents = Money.parseCents(text.removePrefix("+").removePrefix("-").trim()) ?: return null
        return if (negative) -cents else cents
    }
}
