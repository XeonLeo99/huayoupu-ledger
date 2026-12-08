package net.ankio.ledger.data

import net.ankio.ledger.core.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID

/** Explicit, previewed financial import. CSV never grants capture permissions or loads image URLs. */
object LedgerCsvImport {
    const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_ROWS = 50_000
    private val general = listOf("时间","分类","类型","金额","币种","商户","备注","账单UID","交易订单号","识别来源","来源应用","录入时间","时间来源","原付款金额","已退款金额","退款渠道","退款模式","退款单号","账单状态")
    private val qianji = listOf("时间","分类","二级分类","类型","金额","账户1","账户2","备注","账单标记","手续费","优惠券","标签","账单图片")
    data class RowError(val row:Int, val message:String)
    data class Document(val format:String, val records:List<LedgerRecord>, val errors:List<RowError>, val totalRows:Int, val paymentStatement:Boolean=false)
    data class Preview(val format:String, val total:Int, val ready:Int, val duplicates:Int, val errors:List<RowError>, val samples:List<LedgerRecord>, val review:Int=0)
    data class Result(val imported:Int, val duplicates:Int, val invalid:Int, val review:Int=0)

    fun read(input:InputStream):Document {
        val bytes=ByteArrayOutputStream()
        val buffer=ByteArray(8192)
        while(true) {
            val count=input.read(buffer)
            if(count<0)break
            require(bytes.size()+count<=MAX_BYTES) { "CSV 超过 8 MB，请分批导入" }
            bytes.write(buffer,0,count)
        }
        val raw=bytes.toByteArray()
        val text=decodeText(raw)
        return readRows(parse(text))
    }

    private fun decodeText(raw:ByteArray):String {
        fun strict(charset:Charset,offset:Int=0):String=charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(raw,offset,raw.size-offset)).toString().removePrefix("\uFEFF")
        return when {
            raw.size>=3 && raw[0]==0xEF.toByte() && raw[1]==0xBB.toByte() && raw[2]==0xBF.toByte() ->
                runCatching { strict(Charsets.UTF_8,3) }.getOrElse { throw IllegalArgumentException("CSV UTF-8 编码损坏") }
            raw.size>=2 && raw[0]==0xFF.toByte() && raw[1]==0xFE.toByte() ->
                runCatching { strict(Charsets.UTF_16LE,2) }.getOrElse { throw IllegalArgumentException("CSV UTF-16LE 编码损坏") }
            raw.size>=2 && raw[0]==0xFE.toByte() && raw[1]==0xFF.toByte() ->
                runCatching { strict(Charsets.UTF_16BE,2) }.getOrElse { throw IllegalArgumentException("CSV UTF-16BE 编码损坏") }
            else -> try {
                strict(Charsets.UTF_8)
            } catch(_:java.nio.charset.CharacterCodingException) {
                // Older Alipay exports are commonly GBK/GB18030 encoded. Keep strict
                // decoding so a damaged file is rejected instead of creating garbled bills.
                try {
                    strict(Charset.forName("GB18030"))
                } catch(_:Exception) { throw IllegalArgumentException("CSV 编码须为 UTF-8、GBK 或 UTF-16") }
            }
        }
    }

    internal fun readRows(rows:List<List<String>>, spreadsheet:Boolean=false, date1904:Boolean=false):Document {
        require(rows.isNotEmpty()) { "CSV 没有表头" }
        // Official WeChat exports contain explanatory rows before the header. Find the
        // first known schema instead of assuming row 1 is the header.
        val headerIndex=rows.indexOfFirst { row -> isOwnHeader(row) || isQianjiHeader(row) || officialKind(row)!=null }
        require(headerIndex>=0) { "请选择花有谱、钱迹、微信或支付宝账单 CSV" }
        val header=rows[headerIndex].map { it.trim().removePrefix("\uFEFF") }
        val own=isOwnHeader(header)
        val qi=isQianjiHeader(header)
        val official=officialKind(header)
        require(header.filter(String::isNotBlank).distinct().size==header.count(String::isNotBlank)) { "账单表头包含重复列" }
        require(rows.size-headerIndex-1<=MAX_ROWS) { "最多导入 50000 笔，请分批导入" }
        val records=mutableListOf<LedgerRecord>()
        val errors=mutableListOf<RowError>()
        val occurrences=mutableMapOf<String,Int>()
        val dataRows=rows.drop(headerIndex+1)
        var footerStarted=false
        var totalDataRows=0
        for((index,row) in dataRows.withIndex()) {
            if(official!=null && isOfficialFooterRow(row,header.size,footerStarted)) {
                footerStarted=true
                continue
            }
            totalDataRows++
            try {
                require(row.size==header.size || spreadsheet && row.size<header.size) { "列数与表头不一致" }
                val fields=header.mapIndexed { column,key -> key to row.getOrElse(column) { "" } }.toMap()
                val normalized=if(official!=null) fields else fields.mapValues { (_,value) -> unescape(value) }
                val record=when {
                    own -> generalRecord(normalized)
                    official!=null -> officialRecord(normalized,official,occurrences,spreadsheet,date1904)
                    else -> {
                    // The file may reorder columns; identity follows the known schema's order.
                    val signature=qianji.joinToString("") { key -> normalized.getValue(key).let { "${it.length}:$it" } }
                    val occurrence=occurrences.getOrDefault(signature,0)
                    occurrences[signature]=occurrence+1
                    qianjiRecord(normalized,UUID.nameUUIDFromBytes(("qianji-v10\u0000$signature\u0000$occurrence").toByteArray()).toString())
                    }
                }
                records.add(record)
            } catch(error:IllegalArgumentException) {
                errors.add(RowError(headerIndex+index+2,error.message ?: "字段无效"))
            }
        }
        return Document(when {
            own -> "花有谱通用 CSV"
            qi -> "钱迹 V10 模板"
            official == OfficialKind.WECHAT -> "微信官方账单 CSV"
            else -> "支付宝官方账单 CSV"
        }.let { if(spreadsheet)it.replace("CSV","XLSX") else it },records,errors,totalDataRows,official!=null)
    }

    private fun isOwnHeader(header:List<String>):Boolean =
        (header.size==general.size && header.toSet()==general.toSet()) ||
            (header.size==general.size+1 && header.toSet()==(general+"标签").toSet()) ||
            (header.size==general.size+2 && header.toSet()==(general+listOf("标签","需要报销")).toSet())

    private fun isQianjiHeader(header:List<String>):Boolean = header.size==qianji.size && header.toSet()==qianji.toSet()

    private enum class OfficialKind { WECHAT, ALIPAY }

    private fun officialKind(header:List<String>):OfficialKind? {
        val names=header.map { it.trim().removePrefix("\uFEFF") }.toSet()
        val wechatRequired=setOf("交易时间","交易对方","收/支","当前状态","交易单号")
        if (wechatRequired.all(names::contains) && names.any { it=="金额(元)" || it=="金额（元）" }) return OfficialKind.WECHAT
        val hasAlipayTime=names.any { it in setOf("交易时间","交易创建时间","付款时间") }
        val hasAlipayId=names.any { it in setOf("交易订单号","交易号") }
        val hasAlipayAmount=names.any { it in setOf("金额","金额(元)","金额（元）") }
        if ("交易对方" in names && hasAlipayTime && hasAlipayId && hasAlipayAmount) return OfficialKind.ALIPAY
        return null
    }

    private fun isOfficialFooterRow(row:List<String>,headerSize:Int,footerStarted:Boolean):Boolean {
        if(row.size>=headerSize)return false
        if(footerStarted)return true
        if(row.size!=1)return false
        val first=row[0].trim()
        return first.startsWith("---") || Regex("^共\\s*[0-9]+\\s*笔").containsMatchIn(first) ||
            first.startsWith("已支出") || first.startsWith("已收入") || first.startsWith("导出时间") || first.startsWith("特别提示")
    }

    private fun officialRecord(
        f:Map<String,String>, kind:OfficialKind,
        occurrences:MutableMap<String,Int>,
        spreadsheet:Boolean=false,
        date1904:Boolean=false,
    ):LedgerRecord {
        fun field(vararg names:String)=names.firstNotNullOfOrNull { f[it]?.replace("\u00A0"," ")?.takeIf(String::isNotBlank) }.orEmpty()
        val time=dateOfficial(field("交易时间","付款时间","交易创建时间"), date1904)
        val rawAmount=field("金额(元)","金额（元）","金额").trim()
        require(rawAmount.isNotBlank()) { "金额为空" }
        val unsignedAmount=rawAmount.removePrefix("+").removePrefix("-").trim()
            .removePrefix("¥").removePrefix("￥").removePrefix("人民币").trim()
        val amount=(Money.parseCents(unsignedAmount)
            ?: if(spreadsheet) parseSpreadsheetFloatCents(unsignedAmount) else null)
            ?.takeIf { it>0 } ?: throw IllegalArgumentException("交易金额无效")
        val direction=when (field("收/支","收/付款","收支").trim()) {
            "支出","付款" -> Direction.EXPENSE
            "收入","收款" -> Direction.INCOME
            else -> throw IllegalArgumentException("仅导入明确标记为收入或支出的交易")
        }
        val status=field("当前状态","交易状态").trim()
        require(status in setOf("支付成功","交易成功","交易完成","收款成功","已收钱","已收款","已到账","转账成功",
            "已转账","朋友已收钱","对方已收钱","对方已收款","已存入零钱","已转入零钱","转账已到账","已入账","等待确认收货")) { "未确认完成或需要单独核对退款" }
        val transaction=field("交易单号","交易订单号","交易号").trim().removePrefix("'").takeUnless { it.isBlank() || it=="/" || it=="-" }
        require(transaction==null || transaction.matches(Regex("[A-Za-z0-9_-]{4,160}"))) { "交易单号格式无效" }
        val merchant=field("交易对方","交易对手","商户").trim().ifBlank { "未命名商户" }
        val category=field("交易类型","交易分类","类型").trim().ifBlank { "其他" }
        require(listOf("退款","充值","提现","还款").none { it in category }) { "退款或账户内部流转需要单独核对" }
        val isWealthReview="理财" in category || "基金" in category
        val product=field("商品","商品说明","商品名称").trim().takeUnless { it=="/" }.orEmpty()
        val remark=field("备注").trim().takeUnless { it=="/" }.orEmpty()
        val note=buildList {
            if(product.isNotBlank()) add("商品：$product")
            if(remark.isNotBlank()) add(remark)
            if(status.isNotBlank()) add("状态：$status")
        }.joinToString("；").also { require(it.length<=500) { "备注超过 500 字" } }
        val provider=if(kind==OfficialKind.WECHAT) "微信" else "支付宝"
        val signature=listOf(provider,time,amount,direction,merchant,transaction.orEmpty()).joinToString("\u0000")
        val occurrence=occurrences.getOrDefault(signature,0)
        occurrences[signature]=occurrence+1
        val uid=UUID.nameUUIDFromBytes(("official-csv\u0000$signature\u0000$occurrence").toByteArray()).toString()
        val reviewReason=if(isWealthReview) "理财/基金交易，请核对或转为账户转账" else ""
        return LedgerRecord(uid=uid,capture=Capture(Source.MANUAL,provider,""),
            bill=ParsedBill(amount,direction,merchant,category,time,transaction,true,reviewReason,true),
            state=if(isWealthReview) RecordState.REVIEW else RecordState.POSTED,reason=reviewReason,note=note)
    }

    private fun parseSpreadsheetFloatCents(value:String):Long? {
        val clean=value.replace(",","")
        if(!Regex("[0-9]+\\.[0-9]{3,20}").matches(clean))return null
        val cents=runCatching {
            BigDecimal(clean).setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact()
        }.getOrNull() ?: return null
        return cents.takeIf { it in 1..Money.MAX_CENTS }
    }

    private val officialTimeFormatters by lazy {
        listOf(
            "uuuu-M-d H:mm:ss", "uuuu-M-d H:mm",
            "uuuu/M/d H:mm:ss", "uuuu/M/d H:mm",
            "uuuu.M.d H:mm:ss", "uuuu.M.d H:mm",
        ).map { DateTimeFormatter.ofPattern(it, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT) }
    }
    private val officialDateFormatters by lazy {
        listOf("uuuu-M-d", "uuuu/M/d", "uuuu.M.d")
            .map { DateTimeFormatter.ofPattern(it, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT) }
    }

    private fun dateOfficial(value:String, date1904:Boolean=false):Long {
        val raw=value.replace('\u00A0',' ').replace('：',':').trim().removePrefix("'").trim()
        // Excel serial date-time (numeric cell <v>46336.3958333333</v>)
        if(Regex("[0-9]{5}(?:\\.[0-9]+)?").matches(raw)) {
            val serial=raw.toDoubleOrNull()
            if(serial!=null && serial in 25_000.0..80_000.0) {
                val wholeDays=kotlin.math.floor(serial).toLong()
                val seconds=kotlin.math.round((serial-wholeDays)*86_400.0).toLong()
                val baseDate=if(date1904) LocalDate.of(1904,1,1) else LocalDate.of(1899,12,30)
                val millis=baseDate.plusDays(wholeDays).atStartOfDay().plusSeconds(seconds)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                if(millis in 1..4_102_444_800_000L)return millis
            }
        }
        val normalized=raw
            .replace(Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日?"), "$1-$2-$3")
            .replace(Regex("(?<=\\d)[Tt](?=\\d)"), " ")
            .replace(Regex("\\.[0-9]{1,9}(?:[Zz]|[+-][0-9]{2}:?[0-9]{2})?$"), "")
            .replace(Regex("(?:[Zz]|[+-][0-9]{2}:[0-9]{2})$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        for(formatter in officialTimeFormatters) {
            val parsed=runCatching { LocalDateTime.parse(normalized, formatter) }.getOrNull() ?: continue
            val millis=parsed.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            if(millis in 1..4_102_444_800_000L)return millis
        }
        for(formatter in officialDateFormatters) {
            val parsed=runCatching { LocalDate.parse(normalized, formatter) }.getOrNull() ?: continue
            val millis=parsed.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            if(millis in 1..4_102_444_800_000L)return millis
        }
        throw IllegalArgumentException("交易时间格式不支持")
    }

    fun preview(store:LedgerStore,document:Document):Preview=synchronized(store) {
        val selected=select(store,document)
        Preview(document.format,document.totalRows,selected.size,document.records.size-selected.size,document.errors,
            selected.take(3),selected.count { it.state==RecordState.REVIEW })
    }

    /** Recheck under the store monitor: recognition may finish while the preview is open. */
    fun apply(store:LedgerStore,document:Document):Result=synchronized(store) {
        val db=store.writableDatabase
        db.beginTransaction()
        try {
            val selected=select(store,document)
            val count=store.merge(selected)
            db.setTransactionSuccessful()
            Result(count,document.records.size-count,document.errors.size,selected.count { it.state==RecordState.REVIEW })
        } finally { db.endTransaction() }
    }

    private fun select(store:LedgerStore,document:Document):List<LedgerRecord> {
        val existing=store.all()
        val uids=existing.mapTo(mutableSetOf()) { it.uid }
        fun identities(record:LedgerRecord)=record.identities+TransactionIdentities.from(record.capture,record.bill)
        val byIdentity=mutableMapOf<TransactionIdentity,MutableList<LedgerRecord>>()
        fun index(record:LedgerRecord) { identities(record).distinct().forEach { byIdentity.getOrPut(it) { mutableListOf() }.add(record) } }
        existing.forEach(::index)
        val postedByAmount=if(document.paymentStatement)existing.filter { it.state==RecordState.POSTED }
            .groupBy { it.bill.direction to (it.bill.refund?.originalAmountCents ?: it.bill.amountCents) } else emptyMap()
        return document.records.mapNotNull { record ->
            val keys=identities(record)
            val duplicate=keys.flatMap { byIdentity[it].orEmpty() }.distinctBy { it.uid }.any { old ->
                val oldKeys=identities(old)
                (!document.paymentStatement || old.state==RecordState.POSTED || old.capture.source!=Source.NOTIFICATION) &&
                    keys.any { it in oldKeys } &&
                    (if(document.paymentStatement)old.bill.refund?.originalAmountCents ?: old.bill.amountCents else old.bill.amountCents)==record.bill.amountCents &&
                    old.bill.direction==record.bill.direction &&
                    keys.none { key -> oldKeys.any { it.scope==key.scope && it.value!=key.value } }
            }
            if(record.uid in uids || duplicate)return@mapNotNull null
            val nearby=postedByAmount[record.bill.direction to record.bill.amountCents].orEmpty().any { old ->
                val oldKeys=identities(old)
                val conflicting=keys.any { key -> oldKeys.any { it.scope==key.scope && it.value!=key.value } }
                val merchant=MerchantNames.key(record.bill.merchant)
                !conflicting && merchant!=null && merchant !in setOf("未命名商户","未知商户","其他") &&
                    merchant==MerchantNames.key(old.bill.merchant) &&
                    kotlin.math.abs(record.bill.occurredAt-old.bill.occurredAt)<=120_000 &&
                    (old.bill.timeExplicit || old.capture.source==Source.OCR && DuplicateDetector.identityScope(old.capture)==DuplicateDetector.identityScope(record.capture))
            }
            val selected=if(nearby)record.copy(state=RecordState.REVIEW,reason="疑似与已有账单重复，请核对交易时间") else record
            uids.add(record.uid)
            index(selected)
            selected
        }
    }

    private fun generalRecord(f:Map<String,String>):LedgerRecord {
        fun field(key:String,max:Int=1024)=f.getValue(key).also { require(it.length<=max) { "$key 过长" } }
        require(field("币种").uppercase(Locale.ROOT) in setOf("CNY","RMB","人民币")) { "仅支持人民币" }
        require(field("账单状态")=="已入账") { "仅支持已入账账单" }
        val uid=field("账单UID",160).also {
            val canonical=runCatching { UUID.fromString(it).toString() }.getOrNull()
            require(canonical==it) { "账单 UID 须为规范 UUID" }
        }
        val direction=direction(field("类型"))
        val amount=money(field("金额"),true)
        val original=field("原付款金额")
        val refunded=field("已退款金额")
        val refund=if(original.isNotEmpty() || refunded.isNotEmpty()) {
            val originalCents=money(original)
            val refundedCents=money(refunded)
            val provider=field("退款渠道")
            val mode=field("退款模式")
            val refundId=field("退款单号",160).ifBlank { null }
            require(direction==Direction.EXPENSE && provider in setOf("wechat","alipay") &&
                mode in setOf("single","cumulative") && refundedCents<=originalCents &&
                amount==originalCents-refundedCents && (mode!="single" || refundId!=null)) { "退款净额或退款信息不一致" }
            RefundInfo(provider,originalCents,refundedCents,mode,refundId)
        } else null
        require(amount>0 || refund!=null) { "零金额账单缺少完整退款信息" }
        val source=when(field("识别来源")) {
            "屏幕识别" -> Source.OCR;"图片导入" -> Source.IMAGE;"短信识别" -> Source.SMS
            "通知识别" -> Source.NOTIFICATION;"手动记账" -> Source.MANUAL
            else -> throw IllegalArgumentException("识别来源不支持")
        }
        val explicit=field("时间来源").also { require(it in setOf("交易时间","识别时间")) { "时间来源无效" } }=="交易时间"
        val tags=f["标签"]?.let(BillTags::decode) ?: emptyList()
        val reimbursement=f["需要报销"]?.let { require(it in listOf("是","否")) { "需要报销须为是或否" };it=="是" }
            ?: (BillTags.LEGACY_REIMBURSEMENT in tags)
        return LedgerRecord(uid=uid,capture=Capture(source,field("来源应用"),"",date(field("录入时间"))),
            bill=ParsedBill(amount,direction,field("商户").ifBlank { "未命名商户" },field("分类").ifBlank { "其他" },
                date(field("时间")),field("交易订单号",160).ifBlank { null },true,"",explicit,refund),
            state=RecordState.POSTED,note=field("备注",500),tags=tags-BillTags.LEGACY_REIMBURSEMENT,requiresReimbursement=reimbursement)
    }

    private fun qianjiRecord(f:Map<String,String>,uid:String):LedgerRecord {
        require(f.values.all { it.length<=1024 }) { "字段过长" }
        val direction=direction(f.getValue("类型"))
        val amount=money(f.getValue("金额"))
        require(f.getValue("账单标记").isBlank()) {
            if(f.getValue("账单标记")=="不计收支")"暂不支持不计收支账单，请用通用 CSV 保留退款记录" else "账单标记不支持"
        }
        require(listOf("手续费","优惠券").all { key -> f.getValue(key).isBlank() || money(f.getValue(key),true)==0L }) { "含手续费或优惠券，请先整理为最终金额" }
        val rawNote=f.getValue("备注")
        val merchant=Regex("^商户：([^；]*)").find(rawNote)?.groupValues?.get(1).orEmpty().ifBlank { "导入账单" }
        val transaction=Regex("(?:^|；)交易订单号：([^；]+)").find(rawNote)?.groupValues?.get(1)
        val at=date(f.getValue("时间"))
        val category=listOf(f.getValue("分类"),f.getValue("二级分类")).filter { it.isNotBlank() }.joinToString("/").ifBlank { "其他" }
        val note=buildList {
            if(rawNote.isNotBlank())add(rawNote)
            if(f.getValue("标签").isNotBlank())add("标签：${f.getValue("标签")}")
        }.joinToString("；").also { require(it.length<=500) { "备注超过 500 字" } }
        return LedgerRecord(uid=uid,capture=Capture(Source.MANUAL,"csv:qianji","",at),
            bill=ParsedBill(amount,direction,merchant,category,at,transaction,true,"",true),state=RecordState.POSTED,note=note)
    }

    private fun direction(value:String)=when(value) {
        "支出" -> Direction.EXPENSE;"收入" -> Direction.INCOME
        else -> throw IllegalArgumentException("仅支持支出或收入，不支持转账")
    }
    private fun money(value:String,zero:Boolean=false):Long {
        require(value.matches(Regex("[0-9]+(?:\\.[0-9]{1,2})?"))) { "金额须为非负数字，最多两位小数" }
        val parts=value.split('.')
        val whole=parts[0].toLongOrNull() ?: throw IllegalArgumentException("金额过大")
        require(whole<=Money.MAX_CENTS/100) { "金额过大" }
        val cents=whole*100+(parts.getOrNull(1) ?: "").padEnd(2,'0').toLong()
        require(cents in (if(zero)0 else 1)..Money.MAX_CENTS) { "金额须大于零且在支持范围内" }
        return cents
    }
    private fun date(value:String):Long {
        for(pattern in listOf("yyyy-MM-dd HH:mm:ss","yyyy-MM-dd HH:mm")) {
            val format=SimpleDateFormat(pattern,Locale.ROOT).apply { isLenient=false }
            val position=ParsePosition(0)
            val parsed=format.parse(value,position)
            if(parsed!=null && position.index==value.length && format.format(parsed)==value && parsed.time in 1..4_102_444_800_000L)return parsed.time
        }
        throw IllegalArgumentException("时间格式须为 yyyy-MM-dd HH:mm[:ss]")
    }
    private fun unescape(value:String):String {
        if(!value.startsWith("'"))return value
        val rest=value.substring(1)
        return if(rest.startsWith("'") || rest.length>=15 && rest.all(Char::isDigit) || rest.trimStart().firstOrNull() in listOf('=','+','-','@') ||
            rest.startsWith('\t') || rest.startsWith('\r') || rest.startsWith('\n'))rest else value
    }

    private fun parse(text:String):List<List<String>> {
        val rows=mutableListOf<List<String>>()
        var row=mutableListOf<String>()
        val cell=StringBuilder()
        var quoted=false;var closed=false;var i=0
        fun addCell() { require(row.size<64) { "CSV 列数过多" };row.add(cell.toString());cell.setLength(0);closed=false }
        fun addRow() { addCell();if(row.any { it.isNotEmpty() })rows.add(row);row=mutableListOf();require(rows.size<=MAX_ROWS+1) { "最多导入 50000 笔，请分批导入" } }
        while(i<text.length) {
            val c=text[i++]
            if(quoted) {
                if(c=='"') { if(i<text.length && text[i]=='"') { cell.append('"');i++ } else { quoted=false;closed=true } }
                else cell.append(c)
            } else when(c) {
                '"' -> { require(cell.isEmpty() && !closed) { "CSV 引号格式错误" };quoted=true }
                ',' -> addCell()
                '\t',' ' -> if(!closed)cell.append(c)
                '\r' -> { require(i<text.length && text[i++]=='\n') { "CSV 换行格式错误" };addRow() }
                '\n' -> addRow()
                else -> { require(!closed && c!='\u0000') { "CSV 字段格式错误" };cell.append(c) }
            }
            require(cell.length<=32_768) { "CSV 单元格过长" }
        }
        require(!quoted) { "CSV 引号未闭合，文件可能不完整" }
        if(cell.isNotEmpty() || row.isNotEmpty() || closed)addRow()
        return rows
    }
}
