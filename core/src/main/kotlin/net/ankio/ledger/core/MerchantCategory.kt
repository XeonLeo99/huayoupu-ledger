package net.ankio.ledger.core

/** Shared offline keyword-based category inference from merchant/product text. */
internal object MerchantCategory {
    private val transport = Regex("ETC|高速|停车|地铁|公交|公共交通|出租|打车|滴滴|加油", RegexOption.IGNORE_CASE)
    private val dining = Regex("餐厅|餐饮|食堂|饭|咖啡|奶茶|外卖|美食|早餐|火锅")
    private val household = Regex("超市|便利店|百货|日用")
    private val shopping = Regex("淘宝|京东|拼多多|天猫|购物")
    private val medical = Regex("医院|药房|药店|医疗")

    fun infer(content: String, fallback: String = "其他"): String = when {
        transport.containsMatchIn(content) -> "交通出行"
        dining.containsMatchIn(content) -> "餐饮美食"
        household.containsMatchIn(content) -> "日用购物"
        shopping.containsMatchIn(content) -> "购物消费"
        medical.containsMatchIn(content) -> "医疗健康"
        else -> fallback
    }
}
