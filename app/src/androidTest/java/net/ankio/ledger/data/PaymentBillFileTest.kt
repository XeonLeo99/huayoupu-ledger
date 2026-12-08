package net.ankio.ledger.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class PaymentBillFileTest {
    @Test fun encryptedGbkAlipayAsksForPasswordThenImportsWithoutLosingDigits() {
        val csv="""支付宝账单
            |交易时间 ,交易分类 ,交易对方 ,收/支 ,金额 ,交易状态 ,交易订单号 ,
            |2026-10-19 12:02:00 ,餐饮 ,示例商店 ,支出 ,18.00 ,交易成功 ,2026101900001234567890 ,
        """.trimMargin().toByteArray(charset("GB18030"))
        val output=ByteArrayOutputStream()
        ZipOutputStream(output,"test-only".toCharArray()).use { zip ->
            zip.putNextEntry(ZipParameters().apply {
                fileNameInZip="账单.csv"
                isEncryptFiles=true
                encryptionMethod=EncryptionMethod.AES
            })
            zip.write(csv)
            zip.closeEntry()
        }
        val file=output.toByteArray()
        assertFalse(assertThrows(PaymentBillFile.PasswordRequired::class.java) { PaymentBillFile.read(file.inputStream()) }.retry)
        assertTrue(assertThrows(PaymentBillFile.PasswordRequired::class.java) { PaymentBillFile.read(file.inputStream(),"wrong".toCharArray()) }.retry)
        val bill=PaymentBillFile.read(file.inputStream(),"test-only".toCharArray()).records.single().bill
        assertEquals(1800L,bill.amountCents)
        assertEquals("2026101900001234567890",bill.transactionId)
    }

    @Test fun standaloneWechatXlsxSupportsSharedAndInlineStringsAndSparseRows() {
        val headers=listOf("交易时间","交易对方","收/支","金额(元)","当前状态","交易单号","备注")
        val values=listOf("2026-10-19 12:01:02","示例商户","支出","23.50","支付成功","4200000000000123456789")
        val output=ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            fun entry(name:String,text:String) {
                zip.putNextEntry(java.util.zip.ZipEntry(name));zip.write(text.toByteArray());zip.closeEntry()
            }
            entry("xl/sharedStrings.xml","<sst>"+headers.joinToString("") { "<si><t>"+it+"</t></si>" }+"</sst>")
            val header=headers.indices.joinToString("") { """<c t="s"><v>$it</v></c>""" }
            val row=values.joinToString("") { "<c t=\"inlineStr\"><is><t>"+it+"</t></is></c>" }
            entry("xl/worksheets/sheet1.xml","<worksheet><sheetData><row>"+header+"</row><row>"+row+"</row></sheetData></worksheet>")
        }
        val document=PaymentBillFile.read(output.toByteArray().inputStream())
        assertEquals("微信官方账单 XLSX",document.format)
        assertTrue(document.errors.toString(),document.errors.isEmpty())
        assertEquals(2350L,document.records.single().bill.amountCents)
        assertEquals(values.last(),document.records.single().bill.transactionId)
    }

    @Test fun workbookResolvedSheetAndCachedFormulaValueWorkWhileUncachedFormulaFails() {
        val headers=listOf("交易时间","交易对方","收/支","金额(元)","当前状态","交易单号","备注")
        val output=ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            fun entry(name:String,text:String) {
                zip.putNextEntry(java.util.zip.ZipEntry(name));zip.write(text.toByteArray());zip.closeEntry()
            }
            entry("./xl/workbook.xml","""<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="账单" sheetId="1" r:id="rId2"/></sheets></workbook>""")
            entry("./xl/_rels/workbook.xml.rels","""<Relationships><Relationship Id="rId2" Target="worksheets/Sheet2.xml"/></Relationships>""")
            val header=headers.joinToString("") { """<c t="inlineStr"><is><t>$it</t></is></c>""" }
            val row="""<c t="inlineStr"><is><t>2026-10-19 12:01:02</t></is></c><c t="inlineStr"><is><t>示例商户</t></is></c><c t="inlineStr"><is><t>支出</t></is></c><c><f>10+13.5</f><v>23.50</v></c><c t="inlineStr"><is><t>支付成功</t></is></c><c t="inlineStr"><is><t>4200000000000123456789</t></is></c>"""
            entry("./xl/worksheets/Sheet2.xml","<worksheet><sheetData><row>$header</row><row>$row</row></sheetData></worksheet>")
        }
        val document=PaymentBillFile.read(output.toByteArray().inputStream())
        assertEquals("微信官方账单 XLSX",document.format)
        assertEquals(2350L,document.records.single().bill.amountCents)

        val uncached=ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(uncached).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write("""<worksheet><sheetData><row><c><f>1+1</f></c></row></sheetData></worksheet>""".toByteArray())
            zip.closeEntry()
        }
        assertThrows(IllegalArgumentException::class.java) { PaymentBillFile.read(uncached.toByteArray().inputStream()) }
    }

    @Test fun wechatXlsxSupportsExcelSerialDatesIsoUnpaddedTimestampsAndFloatAmounts() {
        val headers=listOf("交易时间","交易对方","收/支","金额(元)","当前状态","交易单号","备注")
        val output=ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            fun entry(name:String,text:String) {
                zip.putNextEntry(java.util.zip.ZipEntry(name));zip.write(text.toByteArray());zip.closeEntry()
            }
            val header=headers.joinToString("") { """<c t="inlineStr"><is><t>$it</t></is></c>""" }
            // Excel serial 46336.3958333333 == 2026-11-10 09:30:00 local time
            val row1="""<c><v>46336.3958333333</v></c><c t="inlineStr"><is><t>瑞幸咖啡</t></is></c><c t="inlineStr"><is><t>支出</t></is></c><c><v>18.599999999999998</v></c><c t="inlineStr"><is><t>支付成功</t></is></c><c t="inlineStr"><is><t>4200000001</t></is></c>"""
            val row2="""<c t="d"><v>2026-12-08T14:30:00.000</v></c><c t="inlineStr"><is><t>转入商户</t></is></c><c t="inlineStr"><is><t>收入</t></is></c><c><v>99.5</v></c><c t="inlineStr"><is><t>已转入零钱</t></is></c><c t="inlineStr"><is><t>4200000002</t></is></c>"""
            val row3="""<c t="inlineStr"><is><t>2026/12/8 9:05:00</t></is></c><c t="inlineStr"><is><t>早餐店</t></is></c><c t="inlineStr"><is><t>支出</t></is></c><c t="inlineStr"><is><t>￥8.00</t></is></c><c t="inlineStr"><is><t>支付成功</t></is></c><c t="inlineStr"><is><t>4200000003</t></is></c>"""
            val preamble=(1..15).joinToString("") { """<row><c t="inlineStr"><is><t>微信账单说明第${it}行</t></is></c></row>""" }
            entry("xl/worksheets/sheet1.xml","<worksheet><sheetData>$preamble<row>$header</row><row>$row1</row><row>$row2</row><row>$row3</row></sheetData></worksheet>")
        }
        val document=PaymentBillFile.read(output.toByteArray().inputStream())
        assertEquals("微信官方账单 XLSX",document.format)
        assertTrue(document.errors.toString(),document.errors.isEmpty())
        assertEquals(3,document.records.size)
        val expectedSerialAt=java.time.LocalDateTime.of(2026,11,10,9,30,0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(expectedSerialAt,document.records[0].bill.occurredAt)
        assertEquals(1860L,document.records[0].bill.amountCents)
        assertEquals(9950L,document.records[1].bill.amountCents)
        assertEquals(800L,document.records[2].bill.amountCents)
    }

    @Test fun wechatXlsxImportsTransfersWealthAndRefundRowsWithoutDroppingThem() {
        val headers=listOf("交易时间","交易类型","交易对方","商品","收/支","金额(元)","支付方式","当前状态","交易单号","商户单号","备注")
        val dataRows=listOf(
            listOf("2026-12-05 10:00:00","转账","张三","微信转账","支出","150.00","零钱","对方已收钱","4200009001","/","/"),
            listOf("2026-12-05 10:10:00","转入零钱通","零钱通","转入","/","1000.00","银行卡","已存入零钱通","4200009002","/","/"),
            listOf("2026-12-05 10:20:00","零钱提现","中国银行","/","/","500.00","零钱","提现成功","4200009003","/","/"),
            listOf("2026-12-05 10:30:00","商户消费","示例商城","商品","支出","80.00","零钱","已全额退款","4200009004","/","/"),
            listOf("2026-12-05 10:40:00","退款","示例商城","退款","收入","80.00","零钱","已退回","4200009005","/","/"),
        )
        val output=ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"))
            val xmlRows=(listOf(headers)+dataRows).joinToString("") { cells ->
                "<row>"+cells.joinToString("") { """<c t="inlineStr"><is><t>$it</t></is></c>""" }+"</row>"
            }
            zip.write("<worksheet><sheetData>$xmlRows</sheetData></worksheet>".toByteArray())
            zip.closeEntry()
        }
        val document=PaymentBillFile.read(output.toByteArray().inputStream())
        assertEquals("微信官方账单 XLSX",document.format)
        assertTrue(document.errors.toString(),document.errors.isEmpty())
        assertEquals(5,document.records.size)
        assertEquals(15_000L,document.records[0].bill.amountCents)
        assertEquals(net.ankio.ledger.core.RecordState.POSTED,document.records[1].state)
        assertTrue(document.records[1].excludedFromStats)
        assertEquals(net.ankio.ledger.core.RecordState.POSTED,document.records[2].state)
        assertTrue(document.records[2].excludedFromStats)
        assertEquals(0L,document.records[3].bill.amountCents)
        assertEquals(8_000L,document.records[3].bill.refund?.refundedCents)
        assertEquals(net.ankio.ledger.core.RecordState.REVIEW,document.records[4].state)
    }
}
