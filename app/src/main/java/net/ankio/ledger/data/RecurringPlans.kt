package net.ankio.ledger.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.core.Source
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

enum class RecurringKind { TRANSFER, EXPENSE }
enum class RecurringFrequency { WEEKLY, BIWEEKLY, MONTHLY }

/** Offline scheduled investment / transfer / fixed-expense plan executed deterministically on local storage. */
data class RecurringPlan(
    val uid: String = UUID.randomUUID().toString(),
    val name: String,
    val kind: RecurringKind = RecurringKind.TRANSFER,
    val fromUid: String,
    val toUid: String? = null,
    val category: String = "投资理财",
    val amountCents: Long,
    val frequency: RecurringFrequency = RecurringFrequency.MONTHLY,
    val dayValue: Int,
    val nextRunDate: String,
    val skipWeekend: Boolean = true,
    val autoPost: Boolean = true,
    val enabled: Boolean = true,
    val lastRunDate: String? = null,
    val note: String = "",
    val matchByNotification: Boolean = false,
    val matchKeywords: String = "",
) {
    fun validate() {
        require(UUID.fromString(uid).toString() == uid) { "计划标识无效" }
        require(name.isNotBlank() && name.length <= 40 && name == name.trim()) { "计划名称需为 1 至 40 个字符" }
        require(UUID.fromString(fromUid).toString() == fromUid) { "扣款账户无效" }
        if (kind == RecurringKind.TRANSFER) {
            require(toUid != null && UUID.fromString(toUid).toString() == toUid) { "请选择转入账户" }
            require(toUid != fromUid) { "转出和转入账户不能相同" }
        }
        require(category.isNotBlank() && category.length <= 40) { "分类名称无效" }
        require(amountCents in 1..Money.MAX_CENTS) { "请输入大于零的有效金额" }
        when (frequency) {
            RecurringFrequency.WEEKLY, RecurringFrequency.BIWEEKLY ->
                require(dayValue in 1..7) { "每周执行日须在周一至周日之间" }
            RecurringFrequency.MONTHLY ->
                require(dayValue in 1..31) { "每月执行日须在 1 至 31 日之间" }
        }
        require(AccountValuation.DATE_REGEX.matches(nextRunDate)) { "下次执行日期格式无效" }
        LocalDate.parse(nextRunDate)
        if (lastRunDate != null) {
            require(AccountValuation.DATE_REGEX.matches(lastRunDate)) { "最近执行日期格式无效" }
            LocalDate.parse(lastRunDate)
        }
        require(note.length <= 500) { "备注最多 500 个字符" }
        require(matchKeywords.length <= 200) { "匹配关键词最多 200 个字符" }
    }
}

class RecurringPlans(private val store: LedgerStore) {
    companion object {
        private const val MAX_CATCH_UP_PERIODS = 12

        internal fun createSchema(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS recurring_plans(
                uid TEXT PRIMARY KEY NOT NULL,
                name TEXT NOT NULL,
                kind TEXT NOT NULL CHECK(kind IN ('TRANSFER','EXPENSE')),
                from_uid TEXT NOT NULL,
                to_uid TEXT,
                category TEXT NOT NULL,
                amount INTEGER NOT NULL CHECK(amount > 0),
                frequency TEXT NOT NULL CHECK(frequency IN ('WEEKLY','BIWEEKLY','MONTHLY')),
                day_value INTEGER NOT NULL,
                next_run_date TEXT NOT NULL,
                skip_weekend INTEGER NOT NULL DEFAULT 1 CHECK(skip_weekend IN (0,1)),
                auto_post INTEGER NOT NULL DEFAULT 1 CHECK(auto_post IN (0,1)),
                enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
                last_run_date TEXT,
                note TEXT NOT NULL,
                match_by_notification INTEGER NOT NULL DEFAULT 0 CHECK(match_by_notification IN (0,1)),
                match_keywords TEXT NOT NULL DEFAULT '')""")
            val existingColumns = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(recurring_plans)", null).use { c ->
                val nameIndex = c.getColumnIndex("name")
                while (c.moveToNext()) if (nameIndex >= 0) existingColumns.add(c.getString(nameIndex))
            }
            if ("match_by_notification" !in existingColumns) {
                db.execSQL("ALTER TABLE recurring_plans ADD COLUMN match_by_notification INTEGER NOT NULL DEFAULT 0")
            }
            if ("match_keywords" !in existingColumns) {
                db.execSQL("ALTER TABLE recurring_plans ADD COLUMN match_keywords TEXT NOT NULL DEFAULT ''")
            }
            db.execSQL("""CREATE TABLE IF NOT EXISTS recurring_runs(
                plan_uid TEXT NOT NULL,
                run_date TEXT NOT NULL,
                target_kind TEXT NOT NULL CHECK(target_kind IN ('TRANSFER','RECORD')),
                target_uid TEXT NOT NULL,
                amount INTEGER NOT NULL,
                from_uid TEXT NOT NULL,
                executed_at INTEGER NOT NULL,
                PRIMARY KEY(plan_uid, run_date))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS recurring_runs_dedup ON recurring_runs(amount, executed_at DESC)")
        }

        internal fun deleteForAccount(db: SQLiteDatabase, accountUid: String) {
            db.delete("recurring_plans", "from_uid=? OR to_uid=?", arrayOf(accountUid, accountUid))
        }

        internal fun hasNearbyTransfer(db: SQLiteDatabase, amountCents: Long, occurredAt: Long): Boolean =
            db.rawQuery(
                "SELECT 1 FROM recurring_runs WHERE target_kind='TRANSFER' AND amount=? AND executed_at BETWEEN ? AND ? LIMIT 1",
                arrayOf(amountCents.toString(), (occurredAt - 2 * 86_400_000L).toString(), (occurredAt + 2 * 86_400_000L).toString()),
            ).use { it.moveToFirst() }

        internal fun effectiveDate(anchor: LocalDate, skipWeekend: Boolean): LocalDate {
            if (!skipWeekend) return anchor
            return when (anchor.dayOfWeek) {
                DayOfWeek.SATURDAY -> anchor.plusDays(2)
                DayOfWeek.SUNDAY -> anchor.plusDays(1)
                else -> anchor
            }
        }

        internal fun nextAnchor(anchor: LocalDate, frequency: RecurringFrequency, dayValue: Int): LocalDate = when (frequency) {
            RecurringFrequency.WEEKLY -> anchor.plusWeeks(1)
            RecurringFrequency.BIWEEKLY -> anchor.plusWeeks(2)
            RecurringFrequency.MONTHLY -> {
                val nextMonth = anchor.plusMonths(1)
                nextMonth.withDayOfMonth(minOf(dayValue, nextMonth.lengthOfMonth()))
            }
        }

        fun initialAnchor(fromDate: LocalDate, frequency: RecurringFrequency, dayValue: Int): LocalDate = when (frequency) {
            RecurringFrequency.WEEKLY, RecurringFrequency.BIWEEKLY -> {
                val target = DayOfWeek.of(dayValue)
                val diff = (target.value - fromDate.dayOfWeek.value + 7) % 7
                fromDate.plusDays(diff.toLong())
            }
            RecurringFrequency.MONTHLY -> {
                val thisMonth = fromDate.withDayOfMonth(minOf(dayValue, fromDate.lengthOfMonth()))
                if (!thisMonth.isBefore(fromDate)) thisMonth else nextAnchor(thisMonth, frequency, dayValue)
            }
        }
    }

    fun list(): List<RecurringPlan> = synchronized(store) {
        store.readableDatabase.query("recurring_plans", null, null, null, null, null, "enabled DESC, next_run_date ASC, name ASC")
            .use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    fun get(uid: String): RecurringPlan? = synchronized(store) {
        store.readableDatabase.query("recurring_plans", null, "uid=?", arrayOf(uid), null, null, null)
            .use { if (it.moveToFirst()) read(it) else null }
    }

    fun save(plan: RecurringPlan): RecurringPlan = synchronized(store) {
        plan.validate()
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            requireNotNull(AccountPostings.account(db, plan.fromUid)) { "扣款账户已不存在" }
            if (plan.kind == RecurringKind.TRANSFER) {
                requireNotNull(AccountPostings.account(db, requireNotNull(plan.toUid))) { "转入账户已不存在" }
            }
            db.insertWithOnConflict("recurring_plans", null, values(plan), SQLiteDatabase.CONFLICT_REPLACE)
                .also { check(it != -1L) { "定投计划保存失败" } }
            db.setTransactionSuccessful()
            plan
        } finally {
            db.endTransaction()
        }
    }

    fun delete(uid: String) = synchronized(store) {
        require(UUID.fromString(uid).toString() == uid) { "计划标识无效" }
        store.writableDatabase.delete("recurring_plans", "uid=?", arrayOf(uid))
        Unit
    }

    fun setEnabled(uid: String, enabled: Boolean): RecurringPlan = synchronized(store) {
        val current = requireNotNull(get(uid)) { "计划已不存在" }
        save(current.copy(enabled = enabled))
    }

    fun runDue(today: LocalDate = LocalDate.now()): Int = synchronized(store) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            var count = 0
            for (plan in list().filter { it.enabled && !it.matchByNotification }) {
                var anchor = LocalDate.parse(plan.nextRunDate)
                var lastRun = plan.lastRunDate
                var periods = 0
                var disabled = false
                while (periods < MAX_CATCH_UP_PERIODS) {
                    val effective = effectiveDate(anchor, plan.skipWeekend)
                    if (effective.isAfter(today)) break
                    val runKey = effective.toString()
                    val alreadyRun = db.rawQuery(
                        "SELECT 1 FROM recurring_runs WHERE plan_uid=? AND run_date=?",
                        arrayOf(plan.uid, runKey),
                    ).use { it.moveToFirst() }
                    if (!alreadyRun) {
                        if (!executeEntry(db, plan, effective, runKey)) {
                            disabled = true
                            break
                        }
                        count++
                    }
                    lastRun = runKey
                    anchor = nextAnchor(anchor, plan.frequency, plan.dayValue)
                    periods++
                }
                if (periods > 0 || disabled) {
                    db.update(
                        "recurring_plans",
                        ContentValues().apply {
                            put("next_run_date", anchor.toString())
                            put("last_run_date", lastRun)
                            if (disabled) put("enabled", 0)
                        },
                        "uid=?",
                        arrayOf(plan.uid),
                    )
                }
            }
            db.setTransactionSuccessful()
            count
        } finally {
            db.endTransaction()
        }
    }

    fun executeNow(uid: String, today: LocalDate = LocalDate.now()): Boolean = synchronized(store) {
        val plan = requireNotNull(get(uid)) { "计划已不存在" }
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val runKey = "$today#${System.currentTimeMillis()}"
            check(executeEntry(db, plan, today, runKey)) { "关联账户已不存在，无法执行" }
            val currentAnchor = LocalDate.parse(plan.nextRunDate)
            val next = if (!effectiveDate(currentAnchor, plan.skipWeekend).isAfter(today)) {
                nextAnchor(currentAnchor, plan.frequency, plan.dayValue).toString()
            } else {
                plan.nextRunDate
            }
            db.update(
                "recurring_plans",
                ContentValues().apply {
                    put("next_run_date", next)
                    put("last_run_date", today.toString())
                },
                "uid=?",
                arrayOf(plan.uid),
            )
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    fun matchAndRecordNotification(bill: ParsedBill, rawHintText: String, eventKey: String): Boolean = synchronized(store) {
        val actualCents = bill.amountCents ?: return false
        if (bill.direction != Direction.EXPENSE || actualCents <= 0L) return false
        val normalizedHaystack = "${bill.merchant}\n$rawHintText".lowercase()
        val accountsByUid = store.accounts().associateBy { it.uid }
        val candidates = list().filter { plan ->
            if (!plan.enabled || !plan.matchByNotification || actualCents > plan.amountCents) return@filter false
            val explicitTokens = plan.matchKeywords.split(',', '，', ';', '；', '\n', ' ')
                .map { it.trim().lowercase() }
                .filter { it.length >= 2 }
            val fallbackTokens = buildList {
                if (plan.name.trim().length >= 2) add(plan.name.trim().lowercase())
                plan.toUid?.let { accountsByUid[it]?.name?.trim()?.lowercase() }?.takeIf { it.length >= 2 }?.let(::add)
            }
            val tokens = if (explicitTokens.isNotEmpty()) explicitTokens else fallbackTokens
            tokens.any { it in normalizedHaystack }
        }
        val matched = candidates.singleOrNull() ?: return false
        if (!matched.autoPost) return false
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val runKey = "notif:$eventKey"
            val alreadyRun = db.rawQuery(
                "SELECT 1 FROM recurring_runs WHERE plan_uid=? AND run_date=?",
                arrayOf(matched.uid, runKey),
            ).use { it.moveToFirst() }
            if (alreadyRun) {
                db.setTransactionSuccessful()
                return true
            }
            val occurredDate = Instant.ofEpochMilli(bill.occurredAt).atZone(ZoneId.systemDefault()).toLocalDate()
            val noteText = if (actualCents < matched.amountCents) {
                "定投实扣：${matched.name}（上限 ¥${Money.format(matched.amountCents)}）"
            } else {
                "定投实扣：${matched.name}"
            }.take(500)
            if (!executeEntry(db, matched, occurredDate, runKey, actualCents, bill.occurredAt, noteText)) return false
            db.update(
                "recurring_plans",
                ContentValues().apply { put("last_run_date", occurredDate.toString()) },
                "uid=?",
                arrayOf(matched.uid),
            )
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    internal fun restore(plans: List<RecurringPlan>) = synchronized(store) {
        val db = store.writableDatabase
        check(db.inTransaction()) { "恢复定投计划需要与账户快照处于同一事务" }
        require(plans.size <= 10_000) { "备份定投计划过多" }
        plans.forEach { plan ->
            plan.validate()
            val exists = db.rawQuery("SELECT 1 FROM recurring_plans WHERE uid=?", arrayOf(plan.uid)).use { it.moveToFirst() }
            if (!exists) {
                requireNotNull(AccountPostings.account(db, plan.fromUid)) { "定投扣款账户不存在" }
                if (plan.kind == RecurringKind.TRANSFER) {
                    requireNotNull(AccountPostings.account(db, requireNotNull(plan.toUid))) { "定投转入账户不存在" }
                }
                db.insertOrThrow("recurring_plans", null, values(plan))
            }
        }
    }

    private fun executeEntry(
        db: SQLiteDatabase,
        plan: RecurringPlan,
        effective: LocalDate,
        runKey: String,
        overrideAmountCents: Long? = null,
        overrideOccurredAt: Long? = null,
        overrideNote: String? = null,
    ): Boolean {
        if (AccountPostings.account(db, plan.fromUid) == null) return false
        if (plan.kind == RecurringKind.TRANSFER && (plan.toUid == null || AccountPostings.account(db, plan.toUid) == null)) {
            return false
        }
        val amountCents = overrideAmountCents ?: plan.amountCents
        val occurredAt = overrideOccurredAt ?: effective.atTime(9, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val labelNote = overrideNote ?: if (plan.note.isBlank()) {
            if (plan.kind == RecurringKind.TRANSFER) "定投：${plan.name}" else "周期扣款：${plan.name}"
        } else {
            "${plan.name} · ${plan.note}".take(500)
        }
        val targetUid: String
        val targetKind: String
        if (plan.kind == RecurringKind.TRANSFER) {
            targetKind = "TRANSFER"
            targetUid = UUID.nameUUIDFromBytes("recurring:${plan.uid}:$runKey".toByteArray()).toString()
            AccountTransfers(store).save(
                AccountTransfer(
                    uid = targetUid,
                    fromUid = plan.fromUid,
                    toUid = requireNotNull(plan.toUid),
                    amountCents = amountCents,
                    occurredAt = occurredAt,
                    note = labelNote,
                ),
            )
        } else {
            targetKind = "RECORD"
            targetUid = UUID.nameUUIDFromBytes("recurring-bill:${plan.uid}:$runKey".toByteArray()).toString()
            val capture = Capture(Source.MANUAL, "recurring:${plan.uid}", "", occurredAt)
            val bill = ParsedBill(
                amountCents = amountCents,
                direction = Direction.EXPENSE,
                merchant = plan.name,
                category = plan.category,
                occurredAt = occurredAt,
                transactionId = null,
                reliable = true,
                reason = if (plan.autoPost) "" else "周期扣款待确认",
                timeExplicit = true,
            )
            val record = LedgerRecord(
                uid = targetUid,
                capture = capture,
                bill = bill,
                state = if (plan.autoPost) RecordState.POSTED else RecordState.REVIEW,
                reason = bill.reason,
                note = labelNote,
            )
            if (plan.autoPost) {
                store.saveEdited(record, selectedAccountUid = plan.fromUid, accountSelectionSpecified = true)
            } else {
                store.insertPendingRecurringRecord(db, record, plan.fromUid)
            }
        }
        db.insertOrThrow(
            "recurring_runs",
            null,
            ContentValues().apply {
                put("plan_uid", plan.uid)
                put("run_date", runKey)
                put("target_kind", targetKind)
                put("target_uid", targetUid)
                put("amount", amountCents)
                put("from_uid", plan.fromUid)
                put("executed_at", occurredAt)
            },
        )
        return true
    }

    private fun values(plan: RecurringPlan) = ContentValues().apply {
        put("uid", plan.uid)
        put("name", plan.name)
        put("kind", plan.kind.name)
        put("from_uid", plan.fromUid)
        put("to_uid", plan.toUid)
        put("category", plan.category)
        put("amount", plan.amountCents)
        put("frequency", plan.frequency.name)
        put("day_value", plan.dayValue)
        put("next_run_date", plan.nextRunDate)
        put("skip_weekend", if (plan.skipWeekend) 1 else 0)
        put("auto_post", if (plan.autoPost) 1 else 0)
        put("enabled", if (plan.enabled) 1 else 0)
        put("last_run_date", plan.lastRunDate)
        put("note", plan.note)
        put("match_by_notification", if (plan.matchByNotification) 1 else 0)
        put("match_keywords", plan.matchKeywords)
    }

    private fun read(c: Cursor) = RecurringPlan(
        uid = c.getString(c.getColumnIndexOrThrow("uid")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        kind = RecurringKind.valueOf(c.getString(c.getColumnIndexOrThrow("kind"))),
        fromUid = c.getString(c.getColumnIndexOrThrow("from_uid")),
        toUid = c.getColumnIndexOrThrow("to_uid").let { if (c.isNull(it)) null else c.getString(it) },
        category = c.getString(c.getColumnIndexOrThrow("category")),
        amountCents = c.getLong(c.getColumnIndexOrThrow("amount")),
        frequency = RecurringFrequency.valueOf(c.getString(c.getColumnIndexOrThrow("frequency"))),
        dayValue = c.getInt(c.getColumnIndexOrThrow("day_value")),
        nextRunDate = c.getString(c.getColumnIndexOrThrow("next_run_date")),
        skipWeekend = c.getInt(c.getColumnIndexOrThrow("skip_weekend")) == 1,
        autoPost = c.getInt(c.getColumnIndexOrThrow("auto_post")) == 1,
        enabled = c.getInt(c.getColumnIndexOrThrow("enabled")) == 1,
        lastRunDate = c.getColumnIndexOrThrow("last_run_date").let { if (c.isNull(it)) null else c.getString(it) },
        note = c.getString(c.getColumnIndexOrThrow("note")),
        matchByNotification = c.getColumnIndex("match_by_notification").let { it >= 0 && c.getInt(it) == 1 },
        matchKeywords = c.getColumnIndex("match_keywords").let { if (it >= 0) c.getString(it) else "" },
    )
}
