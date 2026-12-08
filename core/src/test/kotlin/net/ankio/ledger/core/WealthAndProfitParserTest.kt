package net.ankio.ledger.core

import org.junit.Assert.*
import org.junit.Test

class WealthAndProfitParserTest {
    @Test
    fun parsesDailyProfitAndLossNotificationsAndRejectsMarketing() {
        val gain = NotificationProfitParser.parse(
            PaymentApps.ALIPAY,
            "蚂蚁财富\n您持有的基金昨日收益 +52.30 元",
            1000L,
        )!!
        assertEquals(5230L, gain.deltaCents)
        assertEquals("支付宝", gain.providerLabel)

        val loss = NotificationProfitParser.parse(
            PaymentApps.ALIPAY,
            "余额宝昨日盈亏 -18.40元",
            1000L,
        )!!
        assertEquals(-1840L, loss.deltaCents)

        val wordLoss = NotificationProfitParser.parse(
            "com.cmbchina.ccd.pluto.customerView",
            "招商银行\n昨日收益播报：亏损 12.50 元",
            1000L,
        )!!
        assertEquals(-1250L, wordLoss.deltaCents)

        for (noise in listOf(
            "七日年化收益 2.15%",
            "最高预计收益 +88.00 元，点击领取体验金",
            "余额宝昨日收益 0.00 元",
            "优惠券满100减20，收益翻倍",
        )) {
            assertNull(noise, NotificationProfitParser.parse(PaymentApps.ALIPAY, noise, 1000L))
        }
    }

    @Test
    fun parsesSipDeductionNotificationsWithCappedAmount() {
        val sip = NotificationBillParser.parse(
            PaymentApps.ALIPAY,
            "蚂蚁财富\n基金定投买入成功，扣款 100.00 元\n商户：沪深300指数基金",
            2000L,
        )!!
        assertEquals(10_000L, sip.amountCents)
        assertEquals(Direction.EXPENSE, sip.direction)

        val bankSip = NotificationBillParser.parse(
            "com.cmbchina.ccd.pluto.customerView",
            "招商银行\n您尾号8848储蓄卡自动扣款 100.00 元（基金定投申购）",
            2000L,
        )!!
        assertEquals(10_000L, bankSip.amountCents)
    }

    @Test
    fun parsesWealthPortfolioScreenshotByCoordinatesAndInlineLabels() {
        val lines = listOf(
            LocalOcrLine("持有金额(元)", left = 40, top = 120, right = 220, bottom = 155),
            LocalOcrLine("51,240.00", left = 40, top = 165, right = 260, bottom = 215),
            LocalOcrLine("昨日收益", left = 400, top = 120, right = 540, bottom = 155),
            LocalOcrLine("-18.40", left = 400, top = 165, right = 520, bottom = 215),
            LocalOcrLine("收益率 -0.04%", left = 400, top = 225, right = 580, bottom = 255),
        )
        val parsed = WealthSnapshotParser.parse(lines)!!
        assertEquals(5_124_000L, parsed.marketValueCents)
        assertEquals(-1840L, parsed.dailyDeltaCents)
    }
}
