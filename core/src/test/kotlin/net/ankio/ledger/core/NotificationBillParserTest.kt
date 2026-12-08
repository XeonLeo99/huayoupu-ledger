package net.ankio.ledger.core

import org.junit.Assert.*
import org.junit.Test

class NotificationBillParserTest {
    @Test fun extractsOnlyCompletedDebitFromSupportedApp() {
        val bill=NotificationBillParser.parse("com.sankuai.meituan","付款成功\n实付：￥28.60\n商户：示例快递",100L)!!
        assertEquals(2860L,bill.amountCents)
        assertEquals("示例快递",bill.merchant)
        assertEquals(Direction.EXPENSE,bill.direction)
        assertEquals(100L,bill.occurredAt)
        assertFalse(bill.timeExplicit)
        val bank=NotificationBillParser.parse("com.icbc","交易提醒\n您有一笔支出 1,250.50 元，余额 6800 元",100L)!!
        assertEquals(125050L,bank.amountCents)
    }

    @Test fun rejectsAmbiguousPromptChatAndRefund() {
        for(text in listOf("支付成功\n付款金额：¥23.00\n实付金额：¥32.00","待支付\n订单金额 ¥15.30",
            "支付成功\n交易金额 ¥5.678","退款成功\n扣款 ¥23.00","优惠券\n消费 ¥23.00",
            "满100减20\n优惠券消费 ¥80.00","支付宝余额充值成功\n扣款 ¥100.00","订单已提交\n¥23.00")) {
            assertNull(text,NotificationBillParser.parse(PaymentApps.WECHAT,text,100L))
        }
        assertNull(NotificationBillParser.parse("com.example.unknown","扣款成功 ¥23.00",100L))
    }

    @Test fun infersCategoryAndAllowsCompletedPaymentMentioningCouponOrRecharge() {
        val coupon=NotificationBillParser.parse(PaymentApps.WECHAT,
            "付款成功\n已使用优惠券，实付金额：¥23.00\n商户：瑞幸咖啡",100L)!!
        assertEquals(2300L,coupon.amountCents)
        assertEquals("餐饮美食",coupon.category)

        val recharge=NotificationBillParser.parse(PaymentApps.ALIPAY,
            "支付成功\n实付：¥50.00\n商户：中国移动话费充值",100L)!!
        assertEquals(5000L,recharge.amountCents)

        val takeout=NotificationBillParser.parse("com.sankuai.meituan.takeoutnew",
            "支付成功\n实付金额：¥31.50\n商户：示例餐厅",100L)!!
        assertEquals("餐饮美食",takeout.category)
    }

    @Test fun parsesRealAlipayAndWechatConsumptionNotifications() {
        val a1=NotificationBillParser.parse(PaymentApps.ALIPAY,
            "动账提醒\n你有一笔18.50元的消费，点击查看详情",200L)!!
        assertEquals(1850L,a1.amountCents)
        assertEquals(Direction.EXPENSE,a1.direction)

        val a2=NotificationBillParser.parse(PaymentApps.ALIPAY,
            "支付宝消息\n你向瑞幸咖啡付款15.90元",200L)!!
        assertEquals(1590L,a2.amountCents)
        assertEquals("瑞幸咖啡",a2.merchant)
        assertEquals("餐饮美食",a2.category)

        val a3=NotificationBillParser.parse(PaymentApps.ALIPAY,
            "付款通知\n你在美团下单消费 32.00 元（使用花呗）",200L)!!
        assertEquals(3200L,a3.amountCents)
        assertEquals("美团",a3.merchant)

        val a4=NotificationBillParser.parse(PaymentApps.ALIPAY,
            "交易提醒\n淘宝购物消费 88.00 元",200L)!!
        assertEquals(8800L,a4.amountCents)

        val w1=NotificationBillParser.parse(PaymentApps.WECHAT,
            "微信支付\n已支付 ¥19.90",200L)!!
        assertEquals(1990L,w1.amountCents)

        for(noise in listOf(
            "你有一笔18.50元的收款已到账",
            "请于15分钟内付款 28.00 元",
            "立即付款 ¥28.00，逾期订单将取消",
        )) {
            assertNull(noise,NotificationBillParser.parse(PaymentApps.ALIPAY,noise,200L))
        }
    }

    @Test fun extractsExtendedWechatMerchantLabelsAndCorrelatesConcurrentCommerceClues() {
        val noColon=NotificationBillParser.parse(PaymentApps.WECHAT,
            "微信支付\n付款金额 ¥19.90\n收款方 瑞幸咖啡",1_000L)!!
        assertEquals("瑞幸咖啡",noColon.merchant)
        assertEquals("餐饮美食",noColon.category)

        val prefixed=NotificationBillParser.parse(PaymentApps.WECHAT,
            "微信支付\n【麦当劳】已支付 32.50 元",2_000L)!!
        assertEquals("麦当劳",prefixed.merchant)

        val sparse=NotificationBillParser.parse(PaymentApps.WECHAT,
            "微信支付\n已支付 ¥28.00",50_000L)!!
        assertEquals("微信支出",sparse.merchant)
        assertTrue(NotificationBillParser.isPlaceholderMerchant(sparse.merchant))

        val buffer=NotificationBillParser.ClueBuffer()
        val clue=NotificationBillParser.extractCommerceClue("com.sankuai.meituan.takeoutnew",
            "美团外卖\n您的订单已支付，商家【霸王茶姬】正在接单",42_000L)!!
        buffer.record(clue)
        val matched=buffer.matchForBill(sparse)!!
        assertEquals("霸王茶姬",matched.merchant)
        assertEquals("美团外卖",matched.appLabel)
    }
}
