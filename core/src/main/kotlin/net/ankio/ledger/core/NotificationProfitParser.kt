package net.ankio.ledger.core

data class ParsedProfit(
    val deltaCents: Long,
    val occurredAt: Long,
    val providerLabel: String,
    val summary: String,
)

/** Conservative offline parser for daily fund/wealth profit-and-loss notifications. */
object NotificationProfitParser {
    private val apps = mapOf(
        PaymentApps.ALIPAY to "支付宝",
        PaymentApps.WECHAT to "微信",
        "com.cmbchina.ccd.pluto.customerView" to "招商银行",
        "com.cmbchina.ccd.pluto.cmbActivity" to "掌上生活",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.chinamworld.main" to "建设银行",
        "com.icbc" to "工商银行",
        "com.android.bankabc" to "农业银行",
        "com.eastmoney.android.berlin" to "天天基金",
    )
    private val excluded = Regex("预计|预估|最高|七日年化|万份收益|年化收益率|广告|抽奖|红包|体验金|优惠券|满[0-9]+减|待确认|开户|教程")
    private val profitIntent = Regex("(?:昨日|今日|当日|最新|基金|理财|余额宝|持仓|产品)(?:收益|盈亏)|(?:收益|盈亏)播报")
    private const val DECIMAL = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?"
    private val labeledAmount = Regex(
        "(?:昨日收益|今日收益|当日收益|最新收益|昨日盈亏|今日盈亏|当日盈亏|基金盈亏|理财收益|日收益|收益|盈亏)(?:播报)?\\s*[:：为]?\\s*(?:亏(?:损)?|浮亏|盈利|赚)?\\s*([+−-]?\\s*(?:¥|人民币)?\\s*$DECIMAL)(?![0-9.,%])\\s*(?:元|(?=[\\s，,。;；]|$))",
    )
    private val signedFallback = Regex("([+−-]\\s*(?:¥\\s*)?$DECIMAL)(?![0-9.,%])\\s*元?")
    private val negativeContext = Regex("亏|亏损|浮亏|下跌|跌")

    fun supports(packageName: String): Boolean = packageName in apps

    fun parse(packageName: String, text: String, receivedAt: Long): ParsedProfit? {
        val provider = apps[packageName] ?: return null
        val message = normalize(text)
        if (excluded.containsMatchIn(message) || !profitIntent.containsMatchIn(message)) return null
        val labeled = labeledAmount.findAll(message).mapNotNull { match ->
            parseSignedCents(match.groupValues[1], negativeContext.containsMatchIn(message))
        }.distinct().toList()
        val delta = if (labeled.isNotEmpty()) {
            labeled.singleOrNull()
        } else {
            val headlines = message.lineSequence().take(2).joinToString("\n")
            signedFallback.findAll(headlines).mapNotNull { match ->
                parseSignedCents(match.groupValues[1], negativeContext.containsMatchIn(headlines))
            }.distinct().toList().singleOrNull()
        }?.takeIf { it != 0L } ?: return null
        val sign = if (delta > 0) "+" else "-"
        return ParsedProfit(
            deltaCents = delta,
            occurredAt = receivedAt,
            providerLabel = provider,
            summary = "收益播报 ${sign}¥${Money.format(kotlin.math.abs(delta))}",
        )
    }

    private fun parseSignedCents(raw: String, negativeHint: Boolean): Long? {
        val trimmed = raw.trim().replace('−', '-')
        val negative = trimmed.startsWith("-") || (!trimmed.startsWith("+") && negativeHint)
        val unsigned = trimmed.removePrefix("+").removePrefix("-").trim()
        val cents = Money.parseCents(unsigned) ?: return null
        return if (negative) -cents else cents
    }
}
