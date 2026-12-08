package net.ankio.ledger.data

import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import java.util.UUID

enum class AccountType { ASSET, LIABILITY }

/** Current balance, adjusted transactionally by linked bills and explicit balance corrections. */
data class LedgerAccount(
    val id: Long = 0,
    val uid: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String = "",
    val amountCents: Long,
    val kind: String = "custom",
    val type: AccountType = AccountType.ASSET,
    val includedInAssets: Boolean = true,
) {
    fun validate() {
        require(id >= 0) { "账户编号无效" }
        require(UUID.fromString(uid).toString() == uid) { "账户标识无效" }
        require(name.isNotBlank() && name.length <= 40 && name == name.trim()) { "账户名称需为 1 至 40 个字符" }
        require(description.length <= 80) { "账户说明最多 80 个字符" }
        require(amountCents in -Money.MAX_CENTS..Money.MAX_CENTS) { "账户余额无效" }
        require(kind in KINDS) { "账户类型无效" }
    }

    companion object {
        const val MAX_EDITABLE_NAME_LENGTH = 20
        val KINDS = setOf("bank", "alipay", "wechat", "cash", "invest", "fund", "custom") + AccountBanks.entries.map { it.kind }
        fun nameKey(name:String):String = java.text.Normalizer.normalize(name,java.text.Normalizer.Form.NFKC)
            // SQLite's UTF-16 binding consumes a leading BOM; compare the visible stored identity.
            .trim { it.isWhitespace() || it=='\uFEFF' }.lowercase(java.util.Locale.ROOT)
    }
}

/** Stable kind values reuse the existing account/backup schema, including legacy generic cards. */
object AccountBanks {
    data class Bank(val kind: String, val label: String, val icon: String, val badge: String = "", val color: String = "")
    val entries = listOf(
        Bank("bank_icbc", "工商银行", "banks/icbc.png", "工", "#c7000b"),
        Bank("bank_abc", "农业银行", "banks/abc.png", "农", "#008c75"),
        Bank("bank_boc", "中国银行", "banks/boc.png", "中", "#b81c22"),
        Bank("bank_ccb", "建设银行", "banks/ccb.png", "建", "#004b93"),
        Bank("bank_bocom", "交通银行", "banks/bocom.png", "交", "#003678"),
        Bank("bank_cmb", "招商银行", "", "招", "#d9252b"),
        Bank("bank_psbc", "邮储银行", "", "邮", "#007a3d"),
        Bank("bank_citic", "中信银行", "", "信", "#d61518"),
        Bank("bank_spdb", "浦发银行", "", "浦", "#0d4a8c"),
        Bank("bank_cib", "兴业银行", "", "兴", "#005aa9"),
        Bank("bank_pab", "平安银行", "", "平", "#ea5504"),
        Bank("bank_cmbc", "民生银行", "", "民", "#0072bc"),
        Bank("bank_ceb", "光大银行", "", "光", "#6b2d8b"),
        Bank("bank_cgb", "广发银行", "", "广", "#c8161d"),
    )
}

data class CustomCategory(val name: String, val direction: Direction) {
    fun validate() {
        require(name.isNotBlank() && name.length <= 40 && name == name.trim()) { "分类名称需为 1 至 40 个字符" }
    }
}
