package net.ankio.ledger.core

object NotificationBillParser {
    private val apps=mapOf(
        PaymentApps.WECHAT to "微信支出", PaymentApps.ALIPAY to "支付宝支出",
        "com.sankuai.meituan" to "美团", "com.sankuai.meituan.takeoutnew" to "美团外卖",
        "com.unionpay" to "云闪付", "com.cmbchina.ccd.pluto.cmbActivity" to "掌上生活",
        "com.cmbchina.ccd.pluto.customerView" to "招商银行",
        "com.chinamworld.bocmbci" to "中国银行", "com.chinamworld.main" to "建设银行",
        "com.icbc" to "工商银行", "com.android.bankabc" to "农业银行",
    )
    private val hardExcluded=Regex("验证码|密码|退款|撤销|待支付|支付失败|扣款失败|取消|未支付|还款|提现|收款成功|入账成功|(?:零钱|余额|账户|钱包)充值|充值成功")
    private val promoKeyword=Regex("优惠券|满[0-9]+减")
    private val completedPayment=Regex("支付成功|付款成功|扣款成功|交易成功|消费成功|买入成功|申购成功|定投成功")
    private val result=Regex("支付成功|付款成功|扣款成功|交易成功|消费成功|买入成功|申购成功|定投成功|自动扣款|(?:您|您有一笔|账户|银行卡|信用卡|尾号[0-9]{4}.{0,12})(?:已|发生|有一笔)?(?:支出|消费|扣款)")
    private const val DECIMAL = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?"
    private val amountWithLabel=Regex("(?:实付(?:金额)?|支付金额|付款金额|交易金额|消费金额|扣款金额|支出金额|申购金额|定投金额|买入金额|消费|扣款|支出|申购|买入)\\s*[:：]?\\s*((?:¥|人民币)?\\s*$DECIMAL)(?![0-9.,])\\s*(?:元|(?=\\s|$|[，,。]))")
    private val currencyAmount=Regex("(?:¥\\s*($DECIMAL)(?![0-9.,])|($DECIMAL)\\s*元)")
    private val merchant=Regex("(?:商户(?:名称)?|交易对方|收款方)\\s*[:：]\\s*([^\\r\\n，,。;；]{2,48})")
    private val transaction=Regex("(?:^|[\\n\\s，,;；])(?:交易单号|交易号|交易订单号)\\s*[:：]\\s*([A-Za-z0-9_-]{4,160})(?![A-Za-z0-9_-])")

    fun supports(packageName:String):Boolean=packageName in apps

    fun parse(packageName:String,text:String,receivedAt:Long):ParsedBill? {
        val label=apps[packageName] ?: return null
        val message=normalize(text)
        if(hardExcluded.containsMatchIn(message) || !result.containsMatchIn(message))return null
        val labeledAmounts=amountWithLabel.findAll(message).mapNotNull { Money.parseCents(it.groupValues[1]) }.distinct().toList()
        if(promoKeyword.containsMatchIn(message) && !(completedPayment.containsMatchIn(message) && labeledAmounts.size==1))return null
        val headlines=message.lineSequence().take(2).joinToString("\n")
        val cents=(if(labeledAmounts.isNotEmpty()) labeledAmounts.singleOrNull() else
            currencyAmount.findAll(headlines).mapNotNull { Money.parseCents(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
                .distinct().toList().singleOrNull())?.takeIf { it>0 } ?: return null
        val counterparty=merchant.find(message)?.groupValues?.get(1)?.trim()?.takeUnless { it.isBlank() || Regex("[0-9]{7,}").containsMatchIn(it) }
        val categoryFallback=if(packageName=="com.sankuai.meituan.takeoutnew")"餐饮美食" else "其他"
        val category=MerchantCategory.infer(counterparty ?: message,categoryFallback)
        val id=if(packageName==PaymentApps.WECHAT || packageName==PaymentApps.ALIPAY)
            transaction.findAll(message).map { it.groupValues[1] }.distinct().singleOrNull() else null
        return ParsedBill(cents,Direction.EXPENSE,counterparty ?: label,category,receivedAt,id,true,"请核对支付通知",false)
    }
}
