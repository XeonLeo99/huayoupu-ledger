package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LedgerCsvImportTest {
    private val context=ApplicationProvider.getApplicationContext<Context>()
    private val stores=mutableListOf<Pair<String,LedgerStore>>()
    private val at=1_790_000_000_000L
    private fun store():LedgerStore {
        val name="csv-import-${UUID.randomUUID()}.db"
        return LedgerStore(context,name).also { stores.add(name to it) }
    }
    private fun record(amount:Long=12345,direction:Direction=Direction.EXPENSE)=LedgerRecord(
        capture=Capture(Source.OCR,"com.taobao.taobao","private OCR",at+1000),
        bill=ParsedBill(amount,direction,"导入验证商户","日用购物",at,"512781660045037738",true,"",true),
        state=RecordState.POSTED,note="备注,\"尺码\"\r\n第二行🙂")
    private fun csv(records:List<LedgerRecord>,format:LedgerCsvExport.Format=LedgerCsvExport.Format.GENERAL)=ByteArrayOutputStream()
        .also { LedgerCsvExport.write(records,format,it) }.toByteArray()
    private fun read(bytes:ByteArray)=LedgerCsvImport.read(bytes.inputStream())
    private fun rejected(bytes:ByteArray) {
        try { read(bytes);fail("malformed CSV accepted") } catch(_:Exception) { }
    }
    @After fun close() { stores.forEach { (name,store) -> store.all().forEach { store.delete(it.id) };store.close();context.deleteDatabase(name) } }

    @Test fun generalRoundTripPreservesNetRefundLongIdsIncomeAndQuotedMultiline() {
        val source=record().copy(bill=record().bill.copy(merchant="小王,\"精选\"🙂",amountCents=3654,
            refund=RefundInfo("alipay",10000,6346)))
        val full=record(0).copy(bill=record(0).bill.copy(transactionId="512781660045037739",refund=RefundInfo("wechat",10000,10000)))
        val income=record(25000,Direction.INCOME).copy(bill=record(25000,Direction.INCOME).bill.copy(occurredAt=at-90L*86400000,transactionId=null))
        val document=read(csv(listOf(source,full,income)))
        assertTrue(document.errors.isEmpty());assertEquals(3,document.records.size)
        val imported=document.records.first()
        assertEquals(source.uid,imported.uid);assertEquals(source.note,imported.note)
        assertEquals(source.bill,imported.bill);assertEquals("",imported.capture.text)
        assertEquals(full.bill,document.records[1].bill)
        val target=store();assertEquals(3,LedgerCsvImport.preview(target,document).ready)
        assertEquals(3,LedgerCsvImport.apply(target,document).imported)
        assertEquals(3,target.all().size)
        assertEquals(0L,target.all().single { it.uid==full.uid }.bill.amountCents)
    }

    @Test fun repeatedImportAndNativeOrderIdentitySkipWithoutOverwritingLocalEdits() {
        val target=store();val source=record();val document=read(csv(listOf(source)))
        assertEquals(1,LedgerCsvImport.apply(target,document).imported)
        val saved=target.all().single();target.saveEdited(saved.copy(note="保留本地备注"))
        assertEquals(1,LedgerCsvImport.preview(target,document).duplicates)
        assertEquals(0,LedgerCsvImport.apply(target,document).imported)
        assertEquals("保留本地备注",target.all().single().note)
        val differentUid=read(csv(listOf(source.copy(uid=UUID.randomUUID().toString()))))
        assertEquals(1,LedgerCsvImport.preview(target,differentUid).duplicates)
        assertEquals(0,LedgerCsvImport.apply(target,differentUid).imported)
        val newOrder=read(csv(listOf(source.copy(uid=UUID.randomUUID().toString(),bill=source.bill.copy(transactionId="512781660045037740")))))
        assertEquals(1,LedgerCsvImport.apply(target,newOrder).imported)
    }

    @Test fun qianjiHeaderMapsDatesCategoriesAndPreservesIdenticalSeparateRows() {
        val first=record().copy(bill=record().bill.copy(transactionId=null),note="独立消费")
        val second=first.copy(uid=UUID.randomUUID().toString())
        val document=read(csv(listOf(first,second),LedgerCsvExport.Format.QIANJI))
        assertEquals(2,document.records.size);assertTrue(document.errors.isEmpty())
        assertEquals("导入验证商户",document.records[0].bill.merchant)
        assertEquals(12345L,document.records[0].bill.amountCents)
        assertNotEquals(document.records[0].uid,document.records[1].uid)
        val target=store();assertEquals(2,LedgerCsvImport.apply(target,document).imported)
        assertEquals(2,LedgerCsvImport.preview(target,document).duplicates)
        assertEquals(0,LedgerCsvImport.apply(target,document).imported)
    }

    @Test fun invalidRowsArePreviewedAndNeverSilentlyRoundedOrImported() {
        val bytes=csv(listOf(record())).toString(Charsets.UTF_8)
        val invalid=bytes.replace("\"123.45\"","\"123.456\"")
        val document=read(invalid.toByteArray())
        assertEquals(1,document.errors.size);assertEquals(2,document.errors.single().row)
        val target=store();assertEquals(0,LedgerCsvImport.preview(target,document).ready)
        assertEquals(0,LedgerCsvImport.apply(target,document).imported)
        assertTrue(target.all().isEmpty())
        val date=bytes.replace(Regex("2026-[0-9]{2}-[0-9]{2}"),"2026-02-31")
        assertEquals(1,read(date.toByteArray()).errors.size)
    }

    @Test fun parserRejectsTruncationUnknownHeadersMalformedUtf8AndOversizedInputs() {
        rejected("时间,金额\n2026-10-19,1.00".toByteArray())
        rejected(csv(listOf(record())).copyOfRange(0,200))
        rejected(byteArrayOf(0xC3.toByte(),0x28))
        rejected(ByteArray(LedgerCsvImport.MAX_BYTES+1) { 65 })
        val bad=csv(listOf(record())).toString(Charsets.UTF_8).replace("\"日用购物\"","\"日用购物\"X")
        rejected(bad.toByteArray())
    }

    @Test fun knownSchemaRestoresSpreadsheetEscapingButPreservesOrdinaryApostrophesAndExactCents() {
        val source=record(1).copy(note="\t=SUM(1)",bill=record(1).bill.copy(merchant="=1+2",category="'原样分类"))
        val parsed=read(csv(listOf(source))).records.single()
        assertEquals(1L,parsed.bill.amountCents);assertEquals(source.note,parsed.note)
        assertEquals(source.bill.merchant,parsed.bill.merchant);assertEquals(source.bill.category,parsed.bill.category)
        for(note in listOf("'=SUM(1)","''保留双引号","'123456789012345678","'普通前缀")) {
            assertEquals(note,read(csv(listOf(source.copy(note=note)))).records.single().note)
        }
        val max=record(Money.MAX_CENTS)
        assertEquals(Money.MAX_CENTS,read(csv(listOf(max))).records.single().bill.amountCents)
    }

    @Test fun databaseFailureRollsBackWholeConfirmedBatchAndDoesNotChangePermissions() {
        val target=store();val channels=ChannelSettings(context)
        val enabled=channels.enabled(ChannelSettings.Channel.OCR)
        val automatic=channels.automaticEnabled();val packages=channels.selectedAutoPackages()
        val first=record();val second=record().copy(bill=record().bill.copy(merchant="拒绝导入",transactionId="512781660045037741"))
        target.writableDatabase.execSQL("CREATE TRIGGER csv_test_abort BEFORE INSERT ON records WHEN NEW.merchant='拒绝导入' BEGIN SELECT RAISE(ABORT,'synthetic failure'); END")
        val document=read(csv(listOf(first,second)))
        assertEquals(2,LedgerCsvImport.preview(target,document).ready)
        try { LedgerCsvImport.apply(target,document);fail("partial import accepted") } catch(_:Exception) { }
        assertTrue(target.all().isEmpty())
        assertEquals(enabled,channels.enabled(ChannelSettings.Channel.OCR));assertEquals(automatic,channels.automaticEnabled())
        assertEquals(packages,channels.selectedAutoPackages())
    }

    @Test fun previewDoesNotPromiseDuplicateRowsCreatedBeforeConfirmationWillBeInserted() {
        val target=store();val source=record();val document=read(csv(listOf(source)))
        assertEquals(1,LedgerCsvImport.preview(target,document).ready)
        target.merge(listOf(source.copy(uid=UUID.randomUUID().toString())))
        val result=LedgerCsvImport.apply(target,document)
        assertEquals(0,result.imported);assertEquals(1,result.duplicates);assertEquals(1,target.all().size)
    }

    @Test fun invalidGeneralUidIsPreviewedRatherThanCreatingAnUnrestorableBackup() {
        val original=record()
        for(uid in listOf("order-123","1-1-1-1-1","ABCDEF00-1234-4567-8901-123456789012")) {
            val document=read(csv(listOf(original.copy(uid=uid))))
            assertEquals(1,document.errors.size)
            assertTrue(document.errors.single().message.contains("UUID"))
            val target=store()
            assertEquals(0,LedgerCsvImport.preview(target,document).ready)
            assertEquals(0,LedgerCsvImport.apply(target,document).imported)
            assertTrue(target.all().isEmpty())
        }
    }

    @Test fun officialWechatCsvFindsHeaderAfterPreambleAndUsesPaymentIdentity() {
        val csv="""
            微信支付账单明细
            申请时间：2026-10-19
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-10-19 12:01:02,商户消费,美团外卖,订单,支出,23.50,零钱,支付成功,42000000000000000001,M001,
        """.trimIndent().replace("\n","\r\n")
        val document=read(csv.toByteArray())
        assertEquals("微信官方账单 CSV",document.format)
        assertTrue(document.errors.isEmpty())
        val record=document.records.single()
        assertEquals(2350L,record.bill.amountCents)
        assertEquals("美团外卖",record.bill.merchant)
        assertEquals("42000000000000000001",record.bill.transactionId)
        assertEquals("微信",record.capture.origin)
        assertTrue(record.bill.timeExplicit)
    }

    @Test fun officialAlipayCsvUsesColumnNamesAndStableUidForRepeatedRows() {
        val csv="""
            账单导出说明
            交易订单号,交易时间,交易分类,交易对方,商品说明,收/付款,金额,交易状态,商家订单号,备注
            A-100,2026/10/19 12:02:00,餐饮,某餐厅,午餐,支出,-18.00,交易成功,A001,
        """.trimIndent().replace("\n","\r\n")
        val first=read(csv.toByteArray())
        val second=read(csv.toByteArray())
        assertEquals("支付宝官方账单 CSV",first.format)
        assertTrue(first.errors.isEmpty())
        assertEquals(1800L,first.records.single().bill.amountCents)
        assertEquals("支付宝",first.records.single().capture.origin)
        assertEquals(first.records.single().uid,second.records.single().uid)
    }

    @Test fun classicGbkAndUtf16AlipayCsvWithFooterSummaryImportsCleanly() {
        val classic="""
            ------------------------------------------------------------------------------------
            支付宝交易记录明细查询
            交易号,商家订单号,交易创建时间,付款时间,类型,交易对方,商品名称,金额（元）,收/支,交易状态,备注
            20261019001,M001,2026-10-19 12:00:00,2026-10-19 12:01:00,即时到账交易,示例咖啡店,拿铁,28.50,支出,交易成功,
            ------------------------------------------------------------------------------------
            共1笔记录
            已支出:1笔，合计28.50元
        """.trimIndent().replace("\n","\r\n")
        val gbkDoc=read(classic.toByteArray(charset("GB18030")))
        assertEquals("支付宝官方账单 CSV",gbkDoc.format)
        assertTrue(gbkDoc.errors.toString(),gbkDoc.errors.isEmpty())
        assertEquals(2850L,gbkDoc.records.single().bill.amountCents)
        assertEquals("20261019001",gbkDoc.records.single().bill.transactionId)

        val utf16Bytes=byteArrayOf(0xFF.toByte(),0xFE.toByte())+classic.toByteArray(Charsets.UTF_16LE)
        val utf16Doc=read(utf16Bytes)
        assertTrue(utf16Doc.errors.toString(),utf16Doc.errors.isEmpty())
        assertEquals(2850L,utf16Doc.records.single().bill.amountCents)
    }

    @Test fun officialImportKeepsNearPaymentsForReviewUnlessDistinctIdsProveSeparateTransactions() {
        val document=read(("交易时间,交易对方,收/支,金额(元),当前状态,交易单号\n"+
            "2026-10-19 12:01:02,示例快递,支出,23.50,支付成功,WX-11111").toByteArray())
        val imported=document.records.single()
        for(existingId in listOf(null,"WX-11111","WX-22222")) {
            val target=store()
            target.merge(listOf(imported.copy(uid=UUID.randomUUID().toString(),capture=imported.capture.copy(source=Source.OCR),
                bill=imported.bill.copy(occurredAt=imported.bill.occurredAt-45_000,transactionId=existingId))))
            val preview=LedgerCsvImport.preview(target,document)
            assertEquals(if(existingId==null)1 else 0,preview.review)
            assertEquals(if(existingId=="WX-11111")1 else 0,preview.duplicates)
            LedgerCsvImport.apply(target,document)
            assertEquals(if(existingId=="WX-22222")2 else 1,target.all().count { it.state==RecordState.POSTED })
        }
    }

    @Test fun qianjiPositiveExcludedRowCannotSilentlyBecomeCountedExpense() {
        val encoded=csv(listOf(record().copy(note="普通备注")),LedgerCsvExport.Format.QIANJI).toString(Charsets.UTF_8)
        // The official template's ninth column is the accounting marker.
        val rows=encoded.split("\r\n").toMutableList()
        val cells=rows[1].split("\",\"").toMutableList()
        cells[8]="不计收支"
        rows[1]=cells.joinToString("\",\"")
        val document=read(rows.joinToString("\r\n").toByteArray())
        assertEquals(1,document.errors.size)
        assertTrue(document.errors.single().message.contains("不计收支"))
        val target=store();assertEquals(0,LedgerCsvImport.apply(target,document).imported)
        assertTrue(target.all().isEmpty())
    }

    @Test fun reorderedQianjiColumnsKeepStableUidAndCannotDuplicateAnImportedBill() {
        val source=record().copy(note="普通备注",bill=record().bill.copy(transactionId=null))
        val bytes=csv(listOf(source,source.copy(uid=UUID.randomUUID().toString())),LedgerCsvExport.Format.QIANJI)
        val original=read(bytes)
        // This fixture has no quoted commas or line breaks; reverse full quoted cells independently.
        val reordered=bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").trimEnd('\r','\n')
            .split("\r\n").joinToString("\r\n") { line ->
                line.removePrefix("\"").removeSuffix("\"").split("\",\"").reversed().joinToString("\",\"","\"","\"")
            }+"\r\n"
        val parsed=read(reordered.toByteArray())
        assertTrue(parsed.errors.isEmpty())
        assertEquals(original.records.map { it.uid },parsed.records.map { it.uid })
        val target=store();assertEquals(2,LedgerCsvImport.apply(target,original).imported)
        assertEquals(2,LedgerCsvImport.preview(target,parsed).duplicates)
        assertEquals(0,LedgerCsvImport.apply(target,parsed).imported)
        assertEquals(2,target.all().size)
        // The general format takes its explicit UID rather than constructing a row signature.
        assertEquals(source.uid,read(csv(listOf(source))).records.single().uid)
    }

    @Test fun alipayWealthRowImportsAsReviewInsteadOfRowError() {
        val header="交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注"
        val row="2026-11-10 09:30:00,投资理财,蚂蚁财富,ant@alipay,沪深300定投,支出,100.00,招商银行,交易成功,202611100001,,定投限额"
        val document=read("$header\n$row\n".toByteArray())
        assertTrue(document.errors.isEmpty())
        assertEquals(1,document.records.size)
        val imported=document.records.single()
        assertEquals(RecordState.REVIEW,imported.state)
        assertEquals(10_000L,imported.bill.amountCents)
        assertTrue(imported.reason.contains("理财"))
        val target=store()
        val result=LedgerCsvImport.apply(target,document)
        assertEquals(1,result.imported)
        assertEquals(1,result.review)
    }

    @Test fun officialWechatAndAlipayImportsTransfersWealthRechargeWithdrawRepaymentAndRefunds() {
        val wechatCsv="""
            微信支付账单明细
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-12-01 09:00:00,转账,张三,微信转账,支出,200.00,零钱,好友已收钱,4200001001,,
            2026-12-01 09:10:00,零钱充值,招商银行,/,/,500.00,招商银行,充值成功,4200001002,,
            2026-12-01 09:20:00,零钱提现,工商银行,/,/,300.00,零钱,提现成功,4200001003,,
            2026-12-01 09:30:00,信用卡还款,广发信用卡,/,/,1200.00,零钱,还款成功,4200001004,,
            2026-12-01 09:40:00,转入零钱通,零钱通,零钱通转入,/,800.00,零钱,已存入零钱通,4200001005,,
            2026-12-01 09:50:00,零钱通转出,零钱通,零钱通转出,/,250.00,零钱通,转出成功,4200001006,,
            2026-12-01 10:00:00,商户消费,外卖商家,午餐,支出,35.00,零钱,已全额退款,4200001007,,
            2026-12-01 10:10:00,商户消费,服饰店,外套,支出,100.00,零钱,已退款(￥25.00),4200001008,,
            2026-12-01 10:20:00,商户消费,超市,日用品,支出,60.00,零钱,已部分退款,4200001009,,
            2026-12-01 10:30:00,微信红包（退款）,/,/,收入,20.00,零钱,已存入零钱,4200001010,,
        """.trimIndent().replace("\n","\r\n")
        val wxDoc=read(wechatCsv.toByteArray())
        assertTrue(wxDoc.errors.toString(),wxDoc.errors.isEmpty())
        assertEquals(10,wxDoc.records.size)

        // Normal external transfer with 支出 is POSTED and counted
        assertEquals(RecordState.POSTED,wxDoc.records[0].state)
        assertFalse(wxDoc.records[0].excludedFromStats)
        assertEquals(Direction.EXPENSE,wxDoc.records[0].bill.direction)
        // Recharge, withdraw, repayment, and neutral `/` wealth rows are imported as POSTED + excludedFromStats (不计收支)
        for(i in 1..4) {
            assertEquals(RecordState.POSTED,wxDoc.records[i].state)
            assertTrue(wxDoc.records[i].excludedFromStats)
            assertEquals(Direction.EXPENSE,wxDoc.records[i].bill.direction)
        }
        assertEquals(RecordState.POSTED,wxDoc.records[5].state)
        assertTrue(wxDoc.records[5].excludedFromStats)
        assertEquals(Direction.INCOME,wxDoc.records[5].bill.direction)
        // Full refund & partial embedded refund compute exact net & RefundInfo
        assertEquals(RecordState.POSTED,wxDoc.records[6].state)
        assertEquals(0L,wxDoc.records[6].bill.amountCents)
        assertEquals(3500L,wxDoc.records[6].bill.refund?.refundedCents)
        assertEquals(RecordState.POSTED,wxDoc.records[7].state)
        assertEquals(7500L,wxDoc.records[7].bill.amountCents)
        assertEquals(2500L,wxDoc.records[7].bill.refund?.refundedCents)
        // Unspecified partial refund & standalone income refund row land in REVIEW safely
        assertEquals(RecordState.REVIEW,wxDoc.records[8].state)
        assertEquals(RecordState.REVIEW,wxDoc.records[9].state)
        assertEquals(Direction.INCOME,wxDoc.records[9].bill.direction)

        val alipayCsv="""
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
            2026-12-02 09:00:00,余额宝,天弘基金,yeb@alipay,余额宝转入,不计收支,1000.00,招商银行,转入成功,A20261202001,,
            2026-12-02 09:05:00,投资理财,蚂蚁财富,ant@alipay,基金赎回,不计收支,400.00,余额,赎回成功,A20261202002,,
            2026-12-02 09:10:00,退款,淘宝卖家,shop@alipay,退款-耳机,不计收支,88.00,余额,退款成功,A20261202003,,
            2026-12-02 09:15:00,餐饮美食,某餐厅,food@alipay,订单取消,不计收支,50.00,余额,交易关闭,A20261202004,,
        """.trimIndent().replace("\n","\r\n")
        val aliDoc=read(alipayCsv.toByteArray())
        assertEquals(3,aliDoc.records.size)
        assertEquals(1,aliDoc.errors.size) // unpaid 交易关闭 stays excluded
        assertTrue(aliDoc.records.all { it.state==RecordState.POSTED && it.excludedFromStats })
        assertEquals(Direction.EXPENSE,aliDoc.records[0].bill.direction)
        assertEquals(Direction.INCOME,aliDoc.records[1].bill.direction)
        assertEquals(Direction.INCOME,aliDoc.records[2].bill.direction)

        val target=store()
        val bank=target.saveAccount(LedgerAccount(name="招行卡",kind="bank_cmb",amountCents=100_000L))
        target.setDefaultAccount(bank.uid)
        val wxPreview=LedgerCsvImport.preview(target,wxDoc)
        assertEquals(5,wxPreview.excluded)
        assertEquals(10,LedgerCsvImport.apply(target,wxDoc).imported)
        val aliRes=LedgerCsvImport.apply(target,aliDoc)
        assertEquals(3,aliRes.imported)
        assertEquals(3,aliRes.excluded)
        assertEquals(0,LedgerCsvImport.apply(target,wxDoc).imported)
        assertEquals(0,LedgerCsvImport.apply(target,aliDoc).imported)

        // Monthly totals & BillReports count ONLY real counted rows: 200.00 + 75.00 = 275.00 expense, 0 income
        val summary=LedgerReadView(target).summary("2026-12")
        assertEquals(27_500L,summary.getJSONObject("totals").getLong("expense"))
        assertEquals(0L,summary.getJSONObject("totals").getLong("income"))
        val report=BillReports(target).generate(BillReport.Criteria("2026-12-01","2026-12-31"))
        assertEquals(27_500L,report.expense)
        assertEquals(0L,report.income)
        // Account balance stays untouched for excluded/unlinked CSV rows
        assertEquals(100_000L,target.getAccount(bank.id)!!.amountCents)

        // Round-trip via General CSV & Backup preserves excludedFromStats
        val exported=csv(target.all())
        val reimported=read(exported)
        assertTrue(reimported.errors.toString(),reimported.errors.isEmpty())
        assertEquals(8,reimported.records.count { it.excludedFromStats })
        val backupJson=LedgerBackup.encode(target,net.ankio.ledger.capture.ChannelSettings(context))
        val decoded=LedgerBackup.decode(backupJson.byteInputStream())
        assertEquals(8,decoded.records.count { it.excludedFromStats })
    }

    @Test fun sparseWechatNotificationPlaceholderUpgradesCleanlyFromBillImportAndDelayedClues() {
        val target=store()
        val t0=java.time.LocalDateTime.of(2026,12,8,12,0,0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        // Historical expense to test merchant suggestions for the same amount
        target.saveEdited(LedgerRecord(
            capture=Capture(Source.MANUAL,"微信","",t0-86_400_000L),
            bill=ParsedBill(1990L,Direction.EXPENSE,"瑞幸咖啡","餐饮美食",t0-86_400_000L,null,true,"",true),
            state=RecordState.POSTED,
        ))

        // Sparse WeChat notification placeholder arrives at t0
        val sparse=NotificationBillParser.parse(PaymentApps.WECHAT,"微信支付\n已支付 ¥19.90",t0)!!
        val notice=target.ingest(Capture(Source.NOTIFICATION,PaymentApps.WECHAT,"扣款 ¥19.90",t0),sparse,requireReview=true) as IngestResult.Saved
        assertEquals("微信支出",notice.record.bill.merchant)
        assertEquals("瑞幸咖啡",target.suggestedMerchants(1990L).first().first)

        // Delayed commerce notification arrives 3 seconds later and enriches the placeholder
        assertTrue(target.enrichPendingNotificationMerchant(t0+3_000L,1990L,"霸王茶姬","餐饮美食","已关联同期通知"))
        assertEquals("霸王茶姬",target.get(notice.record.id)!!.bill.merchant)

        // Another sparse WeChat notification placeholder gets replaced seamlessly when importing official WeChat CSV
        val t1=t0+3600_000L
        val sparse2=NotificationBillParser.parse(PaymentApps.WECHAT,"微信支付\n已支付 ¥26.00",t1)!!
        val notice2=target.ingest(Capture(Source.NOTIFICATION,PaymentApps.WECHAT,"扣款 ¥26.00",t1),sparse2,requireReview=true) as IngestResult.Saved
        val csv="交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"+
            "2026-12-08 13:00:05,商户消费,楼下便利店,便当,支出,26.00,零钱,支付成功,4200008888,/,\n"
        val doc=read(csv.toByteArray())
        assertEquals(1,LedgerCsvImport.apply(target,doc).imported)
        assertNull(target.get(notice2.record.id))
        assertEquals(1,target.all().count { it.bill.amountCents==2600L && it.bill.merchant=="楼下便利店" })
    }
}
