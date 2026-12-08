package net.ankio.ledger.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Daily wealth/fund profit notifications awaiting user account confirmation. */
data class PendingValuation(
    val uid: String = UUID.randomUUID().toString(),
    val providerPackage: String,
    val providerLabel: String,
    val deltaCents: Long,
    val occurredAt: Long,
    val summary: String,
    val dedupKey: String,
    val status: String = STATUS_PENDING,
    val accountUid: String? = null,
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_CONFIRMED = "CONFIRMED"
        const val STATUS_DISMISSED = "DISMISSED"
    }
}

class PendingValuations(private val store: LedgerStore) {
    companion object {
        internal fun createSchema(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS pending_valuations(
                uid TEXT PRIMARY KEY NOT NULL,
                provider_package TEXT NOT NULL,
                provider_label TEXT NOT NULL,
                delta_cents INTEGER NOT NULL,
                occurred_at INTEGER NOT NULL,
                summary TEXT NOT NULL,
                dedup_key TEXT NOT NULL UNIQUE,
                status TEXT NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','CONFIRMED','DISMISSED')),
                account_uid TEXT)""",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS pending_valuations_status_time ON pending_valuations(status, occurred_at DESC)")
        }

        internal fun deleteForAccount(db: SQLiteDatabase, accountUid: String) {
            db.update(
                "pending_valuations",
                ContentValues().apply { putNull("account_uid") },
                "account_uid=?",
                arrayOf(accountUid),
            )
        }
    }

    fun stage(
        providerPackage: String,
        providerLabel: String,
        deltaCents: Long,
        occurredAt: Long,
        summary: String,
    ): PendingValuation? = synchronized(store) {
        if (deltaCents == 0L) return null
        val date = Instant.ofEpochMilli(occurredAt).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        val dedupKey = "$date|$providerLabel|$deltaCents"
        val cleanSummary = summary.trim().take(120)
        require(cleanSummary.isNotEmpty()) { "收益摘要不能为空" }
        val db = store.writableDatabase
        val exists = db.rawQuery("SELECT 1 FROM pending_valuations WHERE dedup_key=?", arrayOf(dedupKey)).use { it.moveToFirst() }
        if (exists) return null
        val item = PendingValuation(
            uid = UUID.randomUUID().toString(),
            providerPackage = providerPackage.take(120),
            providerLabel = providerLabel.take(40),
            deltaCents = deltaCents,
            occurredAt = occurredAt,
            summary = cleanSummary,
            dedupKey = dedupKey,
            status = PendingValuation.STATUS_PENDING,
            accountUid = null,
        )
        db.insertWithOnConflict("pending_valuations", null, values(item), SQLiteDatabase.CONFLICT_IGNORE)
            .takeIf { it != -1L } ?: return null
        item
    }

    fun list(status: String = PendingValuation.STATUS_PENDING): List<PendingValuation> = synchronized(store) {
        store.readableDatabase.query(
            "pending_valuations",
            null,
            "status=?",
            arrayOf(status),
            null,
            null,
            "occurred_at DESC, uid ASC",
        ).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    fun confirm(uid: String, accountUid: String): AccountValuation = synchronized(store) {
        require(UUID.fromString(uid).toString() == uid) { "待确认收益标识无效" }
        require(UUID.fromString(accountUid).toString() == accountUid) { "账户标识无效" }
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val item = db.query(
                "pending_valuations",
                null,
                "uid=? AND status=?",
                arrayOf(uid, PendingValuation.STATUS_PENDING),
                null,
                null,
                null,
            ).use { if (it.moveToFirst()) read(it) else null }
                ?: throw IllegalArgumentException("该收益播报已处理或不存在")
            val date = Instant.ofEpochMilli(item.occurredAt).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            val valuation = AccountValuations(store).record(
                accountUid = accountUid,
                date = date,
                deltaCents = item.deltaCents,
                note = "${item.providerLabel} · ${item.summary}".take(200),
            )
            db.update(
                "pending_valuations",
                ContentValues().apply {
                    put("status", PendingValuation.STATUS_CONFIRMED)
                    put("account_uid", accountUid)
                },
                "uid=?",
                arrayOf(uid),
            )
            db.setTransactionSuccessful()
            valuation
        } finally {
            db.endTransaction()
        }
    }

    fun dismiss(uid: String) = synchronized(store) {
        require(UUID.fromString(uid).toString() == uid) { "待确认收益标识无效" }
        store.writableDatabase.update(
            "pending_valuations",
            ContentValues().apply { put("status", PendingValuation.STATUS_DISMISSED) },
            "uid=? AND status=?",
            arrayOf(uid, PendingValuation.STATUS_PENDING),
        )
        Unit
    }

    private fun values(item: PendingValuation) = ContentValues().apply {
        put("uid", item.uid)
        put("provider_package", item.providerPackage)
        put("provider_label", item.providerLabel)
        put("delta_cents", item.deltaCents)
        put("occurred_at", item.occurredAt)
        put("summary", item.summary)
        put("dedup_key", item.dedupKey)
        put("status", item.status)
        put("account_uid", item.accountUid)
    }

    private fun read(c: Cursor) = PendingValuation(
        uid = c.getString(c.getColumnIndexOrThrow("uid")),
        providerPackage = c.getString(c.getColumnIndexOrThrow("provider_package")),
        providerLabel = c.getString(c.getColumnIndexOrThrow("provider_label")),
        deltaCents = c.getLong(c.getColumnIndexOrThrow("delta_cents")),
        occurredAt = c.getLong(c.getColumnIndexOrThrow("occurred_at")),
        summary = c.getString(c.getColumnIndexOrThrow("summary")),
        dedupKey = c.getString(c.getColumnIndexOrThrow("dedup_key")),
        status = c.getString(c.getColumnIndexOrThrow("status")),
        accountUid = c.getColumnIndexOrThrow("account_uid").let { if (c.isNull(it)) null else c.getString(it) },
    )
}
