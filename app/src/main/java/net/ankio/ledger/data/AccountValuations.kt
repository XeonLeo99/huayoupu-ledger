package net.ankio.ledger.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Money
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

/** Daily wealth/fund profit-loss snapshots. Adjusts account balance without polluting daily expenses or budgets. */
data class AccountValuation(
    val uid: String = UUID.randomUUID().toString(),
    val accountUid: String,
    val date: String,
    val deltaCents: Long,
    val balanceAfterCents: Long,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun validate() {
        require(UUID.fromString(uid).toString() == uid) { "盈亏记录标识无效" }
        require(UUID.fromString(accountUid).toString() == accountUid) { "账户标识无效" }
        require(DATE_REGEX.matches(date)) { "日期格式须为 yyyy-MM-dd" }
        LocalDate.parse(date)
        require(deltaCents != 0L && kotlin.math.abs(deltaCents) <= Money.MAX_CENTS) { "盈亏金额无效" }
        require(balanceAfterCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "市值金额超出范围" }
        require(note.length <= 200) { "备注最多 200 个字符" }
        require(createdAt in 1..4_102_444_800_000L) { "创建时间无效" }
    }

    companion object {
        val DATE_REGEX = Regex("(?:20[0-9]{2}|2100)-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12][0-9]|3[01])")
    }
}

class AccountValuations(private val store: LedgerStore) {
    companion object {
        internal fun createSchema(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS account_valuations(
                uid TEXT PRIMARY KEY NOT NULL,
                account_uid TEXT NOT NULL,
                date TEXT NOT NULL,
                delta_cents INTEGER NOT NULL CHECK(delta_cents <> 0),
                balance_after_cents INTEGER NOT NULL,
                note TEXT NOT NULL,
                created_at INTEGER NOT NULL)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS valuations_account_date ON account_valuations(account_uid, date DESC, created_at DESC)")
        }

        internal fun deleteForAccount(db: SQLiteDatabase, accountUid: String) {
            db.delete("account_valuations", "account_uid=?", arrayOf(accountUid))
        }
    }

    fun record(
        accountUid: String,
        date: String,
        deltaCents: Long? = null,
        marketValueCents: Long? = null,
        note: String = "",
        uid: String = UUID.randomUUID().toString(),
    ): AccountValuation = synchronized(store) {
        require((deltaCents != null) != (marketValueCents != null)) { "请填写今日盈亏或最新市值中的一项" }
        require(UUID.fromString(uid).toString() == uid) { "盈亏记录标识无效" }
        require(UUID.fromString(accountUid).toString() == accountUid) { "账户标识无效" }
        require(AccountValuation.DATE_REGEX.matches(date)) { "日期格式须为 yyyy-MM-dd" }
        LocalDate.parse(date)
        require(note.trim().length <= 200) { "备注最多 200 个字符" }
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val account = requireNotNull(AccountPostings.account(db, accountUid)) { "账户已不存在" }
            require(account.second == AccountType.ASSET) { "仅资产账户支持记录盈亏或市值更新" }
            val delta = deltaCents ?: Math.subtractExact(requireNotNull(marketValueCents), account.first)
            require(delta != 0L) { "盈亏或市值变化不能为 0" }
            val nextBalance = Math.addExact(account.first, delta)
            val entry = AccountValuation(
                uid = uid,
                accountUid = accountUid,
                date = date,
                deltaCents = delta,
                balanceAfterCents = nextBalance,
                note = note.trim(),
                createdAt = System.currentTimeMillis(),
            ).also { it.validate() }
            AccountPostings.adjust(db, accountUid, delta)
            db.insertOrThrow("account_valuations", null, values(entry))
            db.setTransactionSuccessful()
            entry
        } finally {
            db.endTransaction()
        }
    }

    fun delete(uid: String) = synchronized(store) {
        require(UUID.fromString(uid).toString() == uid) { "盈亏记录标识无效" }
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val existing = db.query(
                "account_valuations",
                null,
                "uid=?",
                arrayOf(uid),
                null,
                null,
                null,
            ).use { if (it.moveToFirst()) read(it) else null }
            if (existing != null) {
                requireNotNull(AccountPostings.account(db, existing.accountUid)) { "关联账户已不存在" }
                AccountPostings.adjust(db, existing.accountUid, -existing.deltaCents)
                db.delete("account_valuations", "uid=?", arrayOf(uid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        Unit
    }

    fun summary(accountUid: String, today: String = LocalDate.now().toString()): JSONObject = synchronized(store) {
        val db = store.readableDatabase
        val account = requireNotNull(AccountPostings.account(db, accountUid)) { "账户已不存在" }
        val totalProfit = db.rawQuery(
            "SELECT COALESCE(SUM(delta_cents),0),COUNT(*) FROM account_valuations WHERE account_uid=?",
            arrayOf(accountUid),
        ).use { it.moveToFirst(); it.getLong(0) to it.getInt(1) }
        val todayProfit = db.rawQuery(
            "SELECT COALESCE(SUM(delta_cents),0) FROM account_valuations WHERE account_uid=? AND date=?",
            arrayOf(accountUid, today),
        ).use { it.moveToFirst(); it.getLong(0) }
        val currentBalance = account.first
        JSONObject()
            .put("currentBalanceCents", currentBalance)
            .put("totalProfitCents", totalProfit.first)
            .put("todayProfitCents", todayProfit)
            .put("netInvestedCents", currentBalance - totalProfit.first)
            .put("entryCount", totalProfit.second)
    }

    fun page(accountUid: String, month: String = "", offset: Int = 0, limit: Int = 60): JSONObject = synchronized(store) {
        require(offset in 0..1_000_000 && limit in 1..200) { "分页参数无效" }
        val db = store.readableDatabase
        require(AccountPostings.account(db, accountUid) != null) { "账户已不存在" }
        val where = if (month.isBlank()) "account_uid=?" else {
            require(Regex("(?:20[0-9]{2}|2100)-(?:0[1-9]|1[0-2])").matches(month)) { "月份无效" }
            "account_uid=? AND date LIKE ?"
        }
        val args = if (month.isBlank()) arrayOf(accountUid) else arrayOf(accountUid, "$month-%")
        val rows = JSONArray()
        db.query("account_valuations", null, where, args, null, null, "date DESC, created_at DESC", "$offset,${limit + 1}").use { c ->
            while (c.moveToNext()) {
                val item = read(c)
                rows.put(
                    JSONObject()
                        .put("uid", item.uid)
                        .put("accountUid", item.accountUid)
                        .put("date", item.date)
                        .put("deltaCents", item.deltaCents)
                        .put("balanceAfterCents", item.balanceAfterCents)
                        .put("note", item.note)
                        .put("createdAt", item.createdAt),
                )
            }
        }
        val hasMore = rows.length() > limit
        if (hasMore) rows.remove(rows.length() - 1)
        JSONObject()
            .put("summary", summary(accountUid))
            .put("rows", rows)
            .put("hasMore", hasMore)
            .put("nextOffset", if (hasMore) offset + rows.length() else JSONObject.NULL)
    }

    fun list(accountUid: String? = null): List<AccountValuation> = synchronized(store) {
        store.readableDatabase.query(
            "account_valuations",
            null,
            if (accountUid == null) null else "account_uid=?",
            accountUid?.let { arrayOf(it) },
            null,
            null,
            "date DESC, created_at DESC, uid ASC",
        ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    internal fun restore(items: List<AccountValuation>, existingAccounts: Set<String>): Map<String, Long> = synchronized(store) {
        val db = store.writableDatabase
        check(db.inTransaction()) { "恢复理财盈亏需要与账户快照处于同一事务" }
        require(items.size <= 100_000) { "备份盈亏记录过多" }
        val deltas = mutableMapOf<String, Long>()
        items.forEach { item ->
            item.validate()
            val exists = db.rawQuery("SELECT 1 FROM account_valuations WHERE uid=?", arrayOf(item.uid)).use { it.moveToFirst() }
            if (!exists) {
                val account = requireNotNull(AccountPostings.account(db, item.accountUid)) { "盈亏关联账户不存在" }
                require(account.second == AccountType.ASSET) { "仅资产账户支持盈亏记录" }
                if (item.accountUid in existingAccounts) {
                    deltas[item.accountUid] = Math.addExact(deltas[item.accountUid] ?: 0L, item.deltaCents)
                }
                db.insertOrThrow("account_valuations", null, values(item))
            }
        }
        deltas
    }

    private fun values(item: AccountValuation) = ContentValues().apply {
        put("uid", item.uid)
        put("account_uid", item.accountUid)
        put("date", item.date)
        put("delta_cents", item.deltaCents)
        put("balance_after_cents", item.balanceAfterCents)
        put("note", item.note)
        put("created_at", item.createdAt)
    }

    private fun read(c: Cursor) = AccountValuation(
        uid = c.getString(c.getColumnIndexOrThrow("uid")),
        accountUid = c.getString(c.getColumnIndexOrThrow("account_uid")),
        date = c.getString(c.getColumnIndexOrThrow("date")),
        deltaCents = c.getLong(c.getColumnIndexOrThrow("delta_cents")),
        balanceAfterCents = c.getLong(c.getColumnIndexOrThrow("balance_after_cents")),
        note = c.getString(c.getColumnIndexOrThrow("note")),
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
    )
}
