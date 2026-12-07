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
}
