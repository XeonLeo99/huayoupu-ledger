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
}
