package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class WealthAndRecurringTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val stores = mutableListOf<Pair<String, LedgerStore>>()

    private fun store(): LedgerStore {
        val name = "wealth-${UUID.randomUUID()}.db"
        return LedgerStore(context, name).also { stores.add(name to it) }
    }

    @After
    fun close() {
        stores.forEach { (name, store) ->
            store.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun bankCmbInvestFundAccountsAndValuationsDoNotPolluteExpenseSummaryAndRoundTripBackup() {
        val source = store()
        val cmb = source.saveAccount(LedgerAccount(name = "招商银行储蓄卡", kind = "bank_cmb", amountCents = 100_000))
        val invest = source.saveAccount(LedgerAccount(name = "沪深300基金", kind = "invest", amountCents = 50_000))
        val fund = source.saveAccount(LedgerAccount(name = "个人公积金", kind = "fund", amountCents = 300_000, includedInAssets = false))

        assertEquals("bank_cmb", source.getAccount(cmb.id)?.kind)
        assertEquals("invest", source.getAccount(invest.id)?.kind)
        assertFalse(source.getAccount(fund.id)!!.includedInAssets)

        val valuations = AccountValuations(source)
        val today = LocalDate.now().toString()
        val gain = valuations.record(invest.uid, today, deltaCents = 5230, note = "日盈利")
        assertEquals(55_230L, source.getAccount(invest.id)!!.amountCents)
        val market = valuations.record(invest.uid, today, marketValueCents = 53_390, note = "收盘更新")
        assertEquals(-1840L, market.deltaCents)
        assertEquals(53_390L, source.getAccount(invest.id)!!.amountCents)

        val summary = valuations.summary(invest.uid, today)
        assertEquals(3390L, summary.getLong("totalProfitCents"))
        assertEquals(3390L, summary.getLong("todayProfitCents"))
        assertEquals(50_000L, summary.getLong("netInvestedCents"))

        // Daily profit/loss must not enter monthly expense/income totals.
        val month = today.substring(0, 7)
        val ledgerTotals = LedgerReadView(source).summary(month).getJSONObject("totals")
        assertEquals(0L, ledgerTotals.getLong("expense"))
        assertEquals(0L, ledgerTotals.getLong("income"))

        // Backup v9 preserves banks, invest/fund accounts, valuations and recurring plans.
        val plans = RecurringPlans(source)
        val plan = plans.save(
            RecurringPlan(
                name = "每月定投",
                kind = RecurringKind.TRANSFER,
                fromUid = cmb.uid,
                toUid = invest.uid,
                amountCents = 10_000,
                frequency = RecurringFrequency.MONTHLY,
                dayValue = 15,
                nextRunDate = LocalDate.now().plusDays(5).toString(),
            ),
        )
        val encoded = LedgerBackup.encode(source, ChannelSettings(context))
        val target = store()
        LedgerBackup.restore(target, LedgerBackup.decode(encoded.byteInputStream()))
        assertEquals(53_390L, target.getAccount(target.accounts().single { it.uid == invest.uid }.id)!!.amountCents)
        assertEquals(2, AccountValuations(target).list(invest.uid).size)
        assertEquals(plan.name, RecurringPlans(target).get(plan.uid)?.name)

        valuations.delete(gain.uid)
        assertEquals(48_160L, source.getAccount(invest.id)!!.amountCents)
    }

    @Test
    fun recurringTransferSkipsWeekendIsIdempotentFlagsNearbyNotificationAndConvertsBillToTransfer() {
        val store = store()
        val cmb = store.saveAccount(LedgerAccount(name = "招行卡", kind = "bank_cmb", amountCents = 200_000))
        val invest = store.saveAccount(LedgerAccount(name = "指数基金", kind = "invest", amountCents = 0))
        val plans = RecurringPlans(store)

        // 2026-12-05 is a Saturday -> skipWeekend moves execution to Monday 2026-12-07.
        val plan = plans.save(
            RecurringPlan(
                name = "每周定投",
                kind = RecurringKind.TRANSFER,
                fromUid = cmb.uid,
                toUid = invest.uid,
                amountCents = 100_000,
                frequency = RecurringFrequency.WEEKLY,
                dayValue = 6,
                nextRunDate = "2026-12-05",
                skipWeekend = true,
            ),
        )
        // On Sunday 2026-12-06, Monday has not arrived yet.
        assertEquals(0, plans.runDue(LocalDate.of(2026, 12, 6)))
        // On Monday 2026-12-07, executes once and stays idempotent on repeat calls.
        assertEquals(1, plans.runDue(LocalDate.of(2026, 12, 7)))
        assertEquals(0, plans.runDue(LocalDate.of(2026, 12, 7)))
        assertEquals(100_000L, store.getAccount(cmb.id)!!.amountCents)
        assertEquals(100_000L, store.getAccount(invest.id)!!.amountCents)
        val updatedPlan = plans.get(plan.uid)!!
        assertEquals("2026-12-12", updatedPlan.nextRunDate)
        assertEquals("2026-12-07", updatedPlan.lastRunDate)

        // Notification on the same day with same amount is warned for duplicate check.
        val mondayAt = LocalDate.of(2026, 12, 7).atTime(10, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val noticeResult = store.ingest(
            Capture(Source.NOTIFICATION, "com.cmbchina.ccd.pluto.customerView", "扣款 ¥1000.00", mondayAt),
            ParsedBill(100_000L, Direction.EXPENSE, "基金代扣", "其他", mondayAt, null, true, "请核对支付通知", false),
            requireReview = true,
        ) as IngestResult.Saved
        assertEquals(RecordState.REVIEW, noticeResult.record.state)
        assertTrue(noticeResult.record.reason.contains("定投"))

        // An unlinked expense bill can be converted into a transfer without remaining in expense totals.
        val expense = store.saveEdited(
            LedgerRecord(
                capture = Capture(Source.MANUAL, "manual", "", mondayAt),
                bill = ParsedBill(50_000L, Direction.EXPENSE, "买入理财", "其他", mondayAt, null, true, "", true),
                state = RecordState.POSTED,
            ),
            selectedAccountUid = cmb.uid,
            accountSelectionSpecified = true,
        )
        assertEquals(50_000L, store.getAccount(cmb.id)!!.amountCents)
        val converted = store.convertToTransfer(expense.id, invest.uid)
        assertEquals(50_000L, converted.amountCents)
        assertNull(store.get(expense.id))
        assertEquals(50_000L, store.getAccount(cmb.id)!!.amountCents)
        assertEquals(150_000L, store.getAccount(invest.id)!!.amountCents)
    }

    @Test
    fun floatingSipMatchesActualCappedNotificationAndPendingValuationsConfirmToInvestAccount() {
        val store = store()
        val cmb = store.saveAccount(LedgerAccount(name = "招行卡", kind = "bank_cmb", amountCents = 100_000))
        val invest = store.saveAccount(LedgerAccount(name = "沪深300基金", kind = "invest", amountCents = 50_000))
        val plans = RecurringPlans(store)

        val cappedPlan = plans.save(
            RecurringPlan(
                name = "每日基金定投",
                kind = RecurringKind.TRANSFER,
                fromUid = cmb.uid,
                toUid = invest.uid,
                amountCents = 25_000, // 250元上限
                frequency = RecurringFrequency.WEEKLY,
                dayValue = 1,
                nextRunDate = LocalDate.now().minusDays(2).toString(),
                matchByNotification = true,
                matchKeywords = "沪深300,蚂蚁财富",
            ),
        )
        // Floating notification-matched plans must NEVER blindly run via fixed schedule.
        assertEquals(0, plans.runDue(LocalDate.now()))
        assertEquals(100_000L, store.getAccount(cmb.id)!!.amountCents)

        // Notification arrives with capped 100.00 deduction (<= 250.00 cap) -> creates 100.00 transfer.
        val bill = ParsedBill(10_000L, Direction.EXPENSE, "蚂蚁财富-沪深300指数", "其他", System.currentTimeMillis(), null, true, "", false)
        assertTrue(plans.matchAndRecordNotification(bill, "蚂蚁财富 基金定投买入成功 100.00 元", "ev-1"))
        // Replay with same event key is idempotent.
        assertTrue(plans.matchAndRecordNotification(bill, "蚂蚁财富 基金定投买入成功 100.00 元", "ev-1"))
        assertEquals(90_000L, store.getAccount(cmb.id)!!.amountCents)
        assertEquals(60_000L, store.getAccount(invest.id)!!.amountCents)
        assertEquals(1, AccountTransfers(store).list().size)

        // Deduction exceeding the 250 cap must NOT auto-match this plan.
        val overCap = ParsedBill(26_000L, Direction.EXPENSE, "蚂蚁财富-沪深300指数", "其他", System.currentTimeMillis(), null, true, "", false)
        assertFalse(plans.matchAndRecordNotification(overCap, "蚂蚁财富 260.00", "ev-2"))

        // Pending profit notification staging, deduplication, confirmation and dismissal.
        val pending = PendingValuations(store)
        val first = pending.stage(PaymentApps.ALIPAY, "支付宝", 5230L, 1_790_000_000_000L, "收益播报 +¥52.30")
        assertNotNull(first)
        // Same day/provider/delta dedups cleanly.
        assertNull(pending.stage(PaymentApps.ALIPAY, "支付宝", 5230L, 1_790_000_010_000L, "收益播报 +¥52.30"))
        assertEquals(1, pending.list().size)

        pending.confirm(first!!.uid, invest.uid)
        assertEquals(0, pending.list().size)
        assertEquals(65_230L, store.getAccount(invest.id)!!.amountCents)
        assertEquals(1, AccountValuations(store).list(invest.uid).size)

        val second = pending.stage(PaymentApps.ALIPAY, "支付宝", -1840L, 1_790_086_400_000L, "收益播报 -¥18.40")!!
        pending.dismiss(second.uid)
        assertEquals(0, pending.list().size)
        assertEquals(65_230L, store.getAccount(invest.id)!!.amountCents)
        assertEquals(1, plans.list().count { it.uid == cappedPlan.uid && it.matchByNotification })
    }
}
