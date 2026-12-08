package net.ankio.ledger.core

object NotificationBillParser {
    val placeholderMerchants = setOf("微信支出", "支付宝支出", "未命名商户", "未填写商户")

    private val apps=mapOf(
        PaymentApps.WECHAT to "微信支出", PaymentApps.ALIPAY to "支付宝支出",
        "com.sankuai.meituan" to "美团", "com.sankuai.meituan.takeoutnew" to "美团外卖",
        "com.unionpay" to "云闪付", "com.cmbchina.ccd.pluto.cmbActivity" to "掌上生活",
        "com.cmbchina.ccd.pluto.customerView" to "招商银行",
        "com.chinamworld.bocmbci" to "中国银行", "com.chinamworld.main" to "建设银行",
        "com.icbc" to "工商银行", "com.android.bankabc" to "农业银行",
    )
    private val commerceApps=mapOf(
        "com.sankuai.meituan" to "美团",
        "com.sankuai.meituan.takeoutnew" to "美团外卖",
        "me.ele" to "饿了么",
        "com.taobao.taobao" to "淘宝",
        "com.xunmeng.pinduoduo" to "拼多多",
        "com.jingdong.app.mall" to "京东",
        "com.ss.android.ugc.aweme" to "抖音",
        "com.xingin.xhs" to "小红书",
        "com.sdu.didi.psnger" to "滴滴出行",
        "com.didiglobal.passenger" to "滴滴出行",
        "com.autonavi.minimap" to "高德地图",
        "com.MobileTicket" to "铁路12306",
        "ctrip.android.view" to "携程旅行",
        "com.lucky.luckyclient" to "瑞幸咖啡",
        "com.starbucks.cn" to "星巴克",
        "com.mcdonalds.gma.cn" to "麦当劳",
        "com.yum.kfcsuperservice" to "肯德基",
        "com.unionpay" to "云闪付",
        "com.cmbchina.ccd.pluto.cmbActivity" to "掌上生活",
        "com.cmbchina.ccd.pluto.customerView" to "招商银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.chinamworld.main" to "建设银行",
        "com.icbc" to "工商银行",
        "com.android.bankabc" to "农业银行",
    )
    private val hardExcluded=Regex("验证码|密码|退款|撤销|待支付|待付款|未支付|未付款|支付失败|扣款失败|付款失败|取消|还款|提现|收款成功|入账成功|收款到账|微信收款|已收钱|已收款|收到一笔|赞赏到账|订单已提交|请于.{0,12}(?:付款|支付)|分钟内(?:付款|支付)|(?:去|立即|点击|确认)(?:付款|支付)|(?:零钱|余额|账户|钱包)充值|充值成功")
    private val promoKeyword=Regex("优惠券|满[0-9]+减")
    private val completedPayment=Regex("支付成功|付款成功|扣款成功|交易成功|消费成功|买入成功|申购成功|定投成功")
    private val settledOrderClue=Regex("已支付|已付款|已下单|支付成功|付款成功|下单成功|已接单|正在备餐|正在制作|正在出餐|已出餐|已出票|行程已开始|开始计费|扣款|消费")
    private const val DECIMAL = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?"
    private val result=Regex(
        "支付成功|付款成功|扣款成功|交易成功|消费成功|买入成功|申购成功|定投成功|自动扣款|成功支付|成功付款|已支付|已付款|" +
            "(?:[您你](?:有一笔)?|账户|银行卡|信用卡|花呗|余额宝|零钱|钱包|尾号[0-9]{4}.{0,12})(?:已|发生|有一笔|使用[^\\r\\n]{1,24}|在[^\\r\\n]{1,30}|向[^\\r\\n]{1,30})?(?:支出|消费|扣款|付款)|" +
            "[您你]?向[^\\r\\n]{1,32}(?:付款|支付|转账)|" +
            "(?:有一笔)\\s*(?:¥|人民币)?\\s*$DECIMAL\\s*元的?(?:消费|支出|扣款|付款)|" +
            "(?:支出|消费|扣款|微信支付|支付宝支付|付款给?[^\\s，,。;；:：]{0,24})\\s*[:：]?\\s*(?:¥|人民币)?\\s*$DECIMAL(?:\\s*元|(?=[\\s，,。;；]|$))",
    )
    private val amountWithLabel=Regex("(?:实付(?:金额)?|支付金额|付款金额|交易金额|消费金额|扣款金额|支出金额|申购金额|定投金额|买入金额|消费|扣款|支出|申购|买入|已付款|已支付|付款)\\s*[:：]?\\s*((?:¥|人民币)?\\s*$DECIMAL)(?![0-9.,])\\s*(?:元|(?=\\s|$|[，,。]))")
    private val currencyAmount=Regex("(?:¥\\s*($DECIMAL)(?![0-9.,])|($DECIMAL)\\s*元)")
    private val merchant=Regex("(?:收款商户|消费商户|商家名称|店铺名称|商品名称|商品说明|付款对象|支付对象|对方名称|商户(?:名称)?|交易对方|收款方|商家|门店|店铺)\\s*(?:[:：]|(?=[\\s【「])\\s+)\\s*([^\\r\\n，,。;；]{2,48})")
    private val bracketMerchant=Regex("(?:商家|商户|门店|店铺)\\s*[【「『]([^\\r\\n】」』]{2,48})[】」』]")
    private val inlineMerchant=Regex("(?:[您你]?向|付款给|转账给)\\s*[「『【\"“]?([^\\s，,。;；:：「』】\"”]{2,32}?)[」』】\"”]?(?:付款|支付|转账)|(?:[您你]?在)\\s*[「『【\"“]?([^\\s，,。;；:：「』】\"”]{2,32}?)[」』】\"”]?(?:下单消费|消费|付款|购买)")
    private val leadingMerchant=Regex("^(?!微信支付|支付宝|交易提醒|动账提醒|付款通知|支付通知|消费提醒|系统通知)(?:[【「『]([^\\r\\n】」』]{2,28})[】」』]\\s*[:：-]?\\s*|([^\\r\\n:：-]{2,28})\\s*[:：-]\\s*)(?:已支付|已付款|消费|支付)")
    private val transaction=Regex("(?:^|[\\n\\s，,;；])(?:交易单号|交易号|交易订单号|商户单号)\\s*[:：]\\s*([A-Za-z0-9_-]{4,160})(?![A-Za-z0-9_-])")
    private val noiseMerchants=setOf("微信","微信支付","支付宝","消费","付款","支付","转账","微信支出","支付宝支出","人民币")

    data class CommerceClue(
        val packageName:String,
        val appLabel:String,
        val merchant:String,
        val amountCents:Long?,
        val postedAt:Long,
    )

    fun supports(packageName:String):Boolean=packageName in apps
    fun supportsCommerceContext(packageName:String):Boolean=packageName in commerceApps
    fun isPlaceholderMerchant(merchant:String):Boolean=merchant.trim() in placeholderMerchants
    fun inferCategory(merchant:String,fallback:String="其他"):String=MerchantCategory.infer(merchant,fallback)

    private fun extractExplicitMerchant(message:String):String? {
        val raw=bracketMerchant.find(message)?.groupValues?.get(1)
            ?: merchant.find(message)?.groupValues?.get(1)
            ?: inlineMerchant.find(message)?.let { m -> m.groupValues[1].ifBlank { m.groupValues[2] } }
            ?: message.lineSequence().take(4).firstNotNullOfOrNull { line ->
                leadingMerchant.find(line.trim())?.let { m -> m.groupValues[1].ifBlank { m.groupValues[2] } }
            }
        return raw?.trim()?.trim('【','】','「','」','『','』','"','“','”')
            ?.takeUnless { it.isBlank() || it in noiseMerchants || Regex("[0-9]{7,}").containsMatchIn(it) }
    }

    fun extractCommerceClue(packageName:String,text:String,postedAt:Long):CommerceClue? {
        val appLabel=commerceApps[packageName] ?: return null
        val message=normalize(text)
        if(hardExcluded.containsMatchIn(message))return null
        val cents=currencyAmount.findAll(message).mapNotNull { Money.parseCents(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
            .distinct().toList().singleOrNull()?.takeIf { it>0 }
        if(cents==null && !settledOrderClue.containsMatchIn(message))return null
        val explicit=extractExplicitMerchant(message)
        return CommerceClue(packageName,appLabel,explicit ?: appLabel,cents,postedAt)
    }

    fun parse(packageName:String,text:String,receivedAt:Long):ParsedBill? {
        val label=apps[packageName] ?: return null
        val message=normalize(text)
        if(hardExcluded.containsMatchIn(message) || !result.containsMatchIn(message))return null
        val labeledAmounts=amountWithLabel.findAll(message).mapNotNull { Money.parseCents(it.groupValues[1]) }.distinct().toList()
        if(promoKeyword.containsMatchIn(message) && !(completedPayment.containsMatchIn(message) && labeledAmounts.size==1))return null
        val headlines=message.lineSequence().take(4).joinToString("\n")
        val cents=(if(labeledAmounts.isNotEmpty()) labeledAmounts.singleOrNull() else
            currencyAmount.findAll(headlines).mapNotNull { Money.parseCents(it.groupValues[1].ifEmpty { it.groupValues[2] }) }
                .distinct().toList().singleOrNull())?.takeIf { it>0 } ?: return null
        val counterparty=extractExplicitMerchant(message)
        val categoryFallback=if(packageName=="com.sankuai.meituan.takeoutnew")"餐饮美食" else "其他"
        val category=MerchantCategory.infer(counterparty ?: message,categoryFallback)
        val id=if(packageName==PaymentApps.WECHAT || packageName==PaymentApps.ALIPAY)
            transaction.findAll(message).map { it.groupValues[1] }.distinct().singleOrNull() else null
        return ParsedBill(cents,Direction.EXPENSE,counterparty ?: label,category,receivedAt,id,true,"请核对支付通知",false)
    }

    /** Short-lived in-memory ring buffer correlating WeChat/Alipay placeholder amounts with concurrent commerce notifications. */
    class ClueBuffer(private val windowMs:Long=45_000L, private val maxEntries:Int=20) {
        private val clues=ArrayDeque<CommerceClue>()

        @Synchronized fun record(clue:CommerceClue) {
            prune(clue.postedAt)
            clues.addLast(clue)
            while(clues.size>maxEntries)clues.removeFirst()
        }

        @Synchronized fun matchForBill(bill:ParsedBill):CommerceClue? {
            val amount=bill.amountCents ?: return null
            if(!isPlaceholderMerchant(bill.merchant))return null
            prune(bill.occurredAt)
            val nearby=clues.filter { bill.occurredAt-it.postedAt in -5_000L..windowMs }
            if(nearby.isEmpty())return null
            val exact=nearby.filter { it.amountCents==amount }
            if(exact.isNotEmpty())return exact.distinctBy { it.merchant }.singleOrNull()
            return nearby.filter { it.postedAt<=bill.occurredAt && bill.occurredAt-it.postedAt<=20_000L }
                .distinctBy { it.merchant }.singleOrNull()
        }

        private fun prune(now:Long) {
            while(clues.isNotEmpty() && now-clues.first().postedAt>windowMs)clues.removeFirst()
        }
    }
}
