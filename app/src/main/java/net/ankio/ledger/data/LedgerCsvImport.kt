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
    data class Preview(val format:String, val total:Int, val ready:Int, val duplicates:Int, val errors:List<RowError>, val samples:List<LedgerRecord>, val review:Int=0, val excluded:Int=0)
    data class Result(val imported:Int, val duplicates:Int, val invalid:Int, val review:Int=0, val excluded:Int=0)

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
        val header=rows[headerIndex].map { it.replace('\u00A0',' ').trim().removePrefix("\uFEFF") }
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
        val names=header.map { it.replace('\u00A0',' ').trim().removePrefix("\uFEFF") }.toSet()
        val wechatRequired=setOf("交易时间","交易对方","收/支","当前状态","交易单号")
        if (wechatRequired.all(names::contains) && names.any { it=="金额(元)" || it=="金额（元）" }) return OfficialKind.WECHAT
        val hasAlipayTime=names.any { it in setOf("交易时间","交易创建时间","付款时间") }
        val hasAlipayId=names.any { it in setOf("交易订单号","交易号") }
        val hasAlipayAmount=names.any { it in setOf("金额","金额(元)","金额（元）") }
        if ("交易对方" in names && hasAlipayTime && hasAlipayId && hasAlipayAmount) return OfficialKind.ALIPAY
        return null
    }

    private fun isOfficialFooterText(value:String):Boolean {
        val first=value.trim()
        return first.startsWith("---") || Regex("^共\\s*[0-9]+\\s*笔").containsMatchIn(first) ||
            first.startsWith("已支出") || first.startsWith("已收入") || first.startsWith("导出时间") ||
            first.startsWith("特别提示") || first.startsWith("注：") || first.startsWith("备注：")
    }

    private fun isOfficialFooterRow(row:List<String>,headerSize:Int,footerStarted:Boolean):Boolean {
        val nonBlank=row.filter(String::isNotBlank)
        if(footerStarted)return row.size<headerSize || nonBlank.size<=1 || nonBlank.firstOrNull()?.let(::isOfficialFooterText)==true
        if(nonBlank.size!=1)return false
        return isOfficialFooterText(nonBlank[0])
    }

    private sealed interface RefundParse {
        data object NotRefund:RefundParse
        data class ExactRefund(val refundedCents:Long):RefundParse
        data object UnspecifiedRefund:RefundParse
    }

    private val officialCompletedStatuses=setOf(
        "支付成功","交易成功","交易完成","收款成功","已收钱","已收款","已到账","转账成功",
        "已转账","朋友已收钱","对方已收钱","对方已收款","好友已收钱","好友已收款",
        "已存入零钱","已转入零钱","转账已到账","已入账","等待确认收货","已收账","收账成功",
        "已完成","处理成功","成功",
        "已存入零钱通","已转入零钱通","转入零钱通成功","已从零钱通转出","零钱通转出成功",
        "已转入","已转出","转入成功","转出成功",
        "买入成功","卖出成功","申购成功","赎回成功","确认成功","认购成功","定投成功",
        "已确认","已买入","已卖出","已赎回","已分红","已派息","已发放",
        "收益已发放","收益发放","发放成功","交易确认",
        "充值成功","已充值","提现成功","已提现","提现已到账","已到银行卡","已转至银行卡",
        "还款成功","已还款","还款已到账",
        "等待对方收钱","等待对方收款","待对方收款","待收款",
    )
    private val officialRejectedStatuses=setOf(
        "等待付款","待付款","待支付","已取消","订单取消","交易关闭","已关闭",
        "支付失败","扣款失败","交易失败","转账失败","充值失败","提现失败","还款失败","退款失败",
    )
    private val officialFullRefundStatuses=setOf(
        "已全额退款","全额退款","全额退款成功","已全额退还","已退回","已过期","对方已退还","已退还",
    )
    private val officialPartialRefundStatuses=setOf(
        "已部分退款","部分退款","部分退款成功","已退款","退款成功","退款中","退款处理中",
    )
    private val embeddedRefundAmountRegex=Regex("(?:退款|退回|退还)[\\s(（:：]*[¥￥]?\\s*([0-9,]+(?:\\.[0-9]{1,2})?)\\s*(?:元)?[)）]?")
    private val transactionIdRegex=Regex("[A-Za-z0-9_-]{4,160}")

    private fun parseRefundStatus(status:String,grossCents:Long,columnRefundedCents:Long?):RefundParse {
        if("失败" in status || "拒绝" in status)return RefundParse.NotRefund
        embeddedRefundAmountRegex.find(status)?.groupValues?.getOrNull(1)
            ?.let(Money::parseCents)?.takeIf { it in 1..grossCents }
            ?.let { return RefundParse.ExactRefund(it) }
        if(status in officialFullRefundStatuses)return RefundParse.ExactRefund(grossCents)
        if(columnRefundedCents!=null)return RefundParse.ExactRefund(columnRefundedCents)
        if(status in officialPartialRefundStatuses || ("退款" in status || "退回" in status || "退还" in status))
            return RefundParse.UnspecifiedRefund
        return RefundParse.NotRefund
    }

    private fun parseOfficialAmount(raw:String,spreadsheet:Boolean):Long? {
        val clean=raw
            .removePrefix("+").removePrefix("-").trim()
            .removePrefix("¥").removePrefix("￥").removePrefix("人民币").trim()
            .removePrefix("+").removePrefix("-").trim()
        return (Money.parseCents(clean) ?: if(spreadsheet) parseSpreadsheetFloatCents(clean) else null)
            ?.takeIf { it>0 }
    }

    private fun officialRecord(
        f:Map<String,String>, kind:OfficialKind,
        occurrences:MutableMap<String,Int>,
        spreadsheet:Boolean=false,
        date1904:Boolean=false,
    ):LedgerRecord {
        fun field(vararg names:String)=names.firstNotNullOfOrNull { f[it]?.replace('\u00A0',' ')?.trim()?.takeIf(String::isNotBlank) }.orEmpty()
        val time=dateOfficial(field("交易时间","付款时间","交易创建时间"), date1904)
        val rawAmount=field("金额(元)","金额（元）","金额")
        require(rawAmount.isNotBlank()) { "金额为空" }
        val grossAmount=parseOfficialAmount(rawAmount,spreadsheet) ?: throw IllegalArgumentException("交易金额无效")
        val rawFlow=field("收/支","收/付款","收支")
        val explicitDirection=when (rawFlow) {
            "支出","付款" -> Direction.EXPENSE
            "收入","收款" -> Direction.INCOME
            "/","-","--","不计收支","中性交易","资金转移","其他","无","" -> null
            else -> throw IllegalArgumentException("不支持的收支类型：$rawFlow")
        }
        val status=field("当前状态","交易状态")
        val columnRefunded=field("成功退款（元）","成功退款(元)","已退款金额")
            .takeUnless { it.isBlank() || it in setOf("/","-","--","无") }
            ?.let { parseOfficialAmount(it,spreadsheet) }
            ?.takeIf { it<=grossAmount }
        val refundParse=parseRefundStatus(status,grossAmount,columnRefunded)
        require(status !in officialRejectedStatuses || refundParse !is RefundParse.NotRefund) { "未付款或已关闭交易跳过" }
        require(refundParse !is RefundParse.NotRefund || status in officialCompletedStatuses) { "未确认完成或状态不支持：$status" }

        val rawTransaction=field("交易单号","交易订单号","交易号").removePrefix("'").trim()
            .takeUnless { it.isBlank() || it in setOf("/","-","--","无") }
        val transaction=rawTransaction?.takeIf(transactionIdRegex::matches)
        val merchant=field("交易对方","交易对手","商户").ifBlank { "未命名商户" }
        val category=field("交易类型","交易分类","类型").ifBlank { "其他" }
        val product=field("商品","商品说明","商品名称").takeUnless { it=="/" }.orEmpty()
        val payMethod=field("支付方式","收/付款方式").takeUnless { it=="/" }.orEmpty()
        val remark=field("备注").takeUnless { it=="/" }.orEmpty()
        val provider=if(kind==OfficialKind.WECHAT) "wechat" else "alipay"

        val isRefundRow=refundParse !is RefundParse.NotRefund || listOf("退款","退回","退还").any { it in category || it in product }
        val isWealth=listOf("理财","基金","零钱通","余额宝","余利宝","招财宝","理财通","定投","蚂蚁财富").any { it in category || it in product } ||
            merchant in setOf("零钱通","余额宝","余利宝","蚂蚁财富","腾讯理财通","理财通")
        val isInternalFlow=listOf("充值","提现","还款","亲属卡","亲情卡").any { it in category || it in product }
        val isPendingClaim=status in setOf("等待对方收钱","等待对方收款","待对方收款","待收款")

        val amount:Long
        val direction:Direction
        val refundInfo:RefundInfo?
        val state:RecordState
        val excludedFromStats:Boolean
        val reviewReason:String

        when {
            explicitDirection==Direction.EXPENSE && refundParse is RefundParse.ExactRefund -> {
                amount=grossAmount-refundParse.refundedCents
                direction=Direction.EXPENSE
                refundInfo=RefundInfo(provider,grossAmount,refundParse.refundedCents,"cumulative")
                state=if(isPendingClaim) RecordState.REVIEW else RecordState.POSTED
                excludedFromStats=false
                reviewReason=if(isPendingClaim) "对方暂未收款，请核对最终是否到账或退回" else ""
            }
            explicitDirection==Direction.EXPENSE && isRefundRow -> {
                amount=grossAmount
                direction=Direction.EXPENSE
                refundInfo=null
                state=RecordState.REVIEW
                excludedFromStats=false
                reviewReason="该笔支出存在退款，请核对实付金额"
            }
            explicitDirection==null -> {
                val inflow=isRefundRow || rawAmount.startsWith("+") ||
                    listOf("赎回","卖出","转出","分红","收益","派息","返还","收款").any { it in category || it in product || it in status } ||
                    status in setOf("已存入零钱","已转入零钱","收款成功","已收钱","已收款","收益已发放","收益发放")
                amount=grossAmount
                direction=if(inflow) Direction.INCOME else Direction.EXPENSE
                refundInfo=null
                state=RecordState.POSTED
                excludedFromStats=true
                reviewReason=""
            }
            isRefundRow -> {
                amount=grossAmount
                direction=Direction.INCOME
                refundInfo=null
                state=RecordState.REVIEW
                excludedFromStats=false
                reviewReason="退款入账记录，请核对是否与原支出抵消或确认入账"
            }
            isInternalFlow -> {
                amount=grossAmount
                direction=explicitDirection
                refundInfo=null
                state=RecordState.POSTED
                excludedFromStats=true
                reviewReason=""
            }
            else -> {
                amount=grossAmount
                direction=explicitDirection
                refundInfo=null
                state=if(isWealth || isPendingClaim) RecordState.REVIEW else RecordState.POSTED
                excludedFromStats=false
                reviewReason=when {
                    isWealth -> "理财/基金交易，请核对或转为账户转账"
                    isPendingClaim -> "对方暂未收款，请核对最终是否到账或退回"
                    else -> ""
                }
            }
        }

        val note=buildList {
            if(payMethod.isNotBlank()) add("方式：$payMethod")
            if(product.isNotBlank()) add("商品：$product")
            if(remark.isNotBlank()) add(remark)
            if(rawTransaction!=null && transaction==null) add("单号：$rawTransaction")
            if(status.isNotBlank()) add("状态：$status")
        }.joinToString("；").let { if(it.length>500) it.take(499)+"…" else it }
        val originLabel=if(kind==OfficialKind.WECHAT) "微信" else "支付宝"
        val signature=listOf(originLabel,time,grossAmount,direction,merchant,rawTransaction.orEmpty(),category).joinToString("\u0000")
        val occurrence=occurrences.getOrDefault(signature,0)
        occurrences[signature]=occurrence+1
        val uid=UUID.nameUUIDFromBytes(("official-csv\u0000$signature\u0000$occurrence").toByteArray()).toString()
        return LedgerRecord(uid=uid,capture=Capture(Source.MANUAL,originLabel,""),
            bill=ParsedBill(amount,direction,merchant,category,time,transaction,true,reviewReason,true,refundInfo),
            state=state,reason=reviewReason,note=note,excludedFromStats=excludedFromStats)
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
            selected.take(3),selected.count { it.state==RecordState.REVIEW },selected.count { it.excludedFromStats })
    }

    /** Recheck under the store monitor: recognition may finish while the preview is open. */
    fun apply(store:LedgerStore,document:Document):Result=synchronized(store) {
        val db=store.writableDatabase
        db.beginTransaction()
        try {
            val existing=store.all()
            val selected=select(store,document)
            val upgraded=if(document.paymentStatement) matchedPlaceholderPairs(existing,selected) else emptyList()
            val enriched=if(upgraded.isEmpty()) selected else {
                val extraNotes=upgraded.associate { (newUid,old) -> newUid to old.note }
                selected.map { record ->
                    val oldNote=extraNotes[record.uid]?.takeIf(String::isNotBlank)
                    if(oldNote!=null && oldNote !in record.note) {
                        val merged=listOf(record.note,oldNote).filter(String::isNotBlank).joinToString("；")
                        record.copy(note=if(merged.length>500)merged.take(499)+"…" else merged)
                    } else record
                }
            }
            upgraded.forEach { (_,old) -> store.delete(old.id) }
            val count=store.merge(enriched)
            db.setTransactionSuccessful()
            Result(count,document.records.size-count,document.errors.size,enriched.count { it.state==RecordState.REVIEW },enriched.count { it.excludedFromStats })
        } finally { db.endTransaction() }
    }

    private fun matchedPlaceholderPairs(existing:List<LedgerRecord>,selected:List<LedgerRecord>):List<Pair<String,LedgerRecord>> {
        val placeholders=existing.filter { old ->
            old.state==RecordState.REVIEW && old.capture.source==Source.NOTIFICATION &&
                NotificationBillParser.isPlaceholderMerchant(old.bill.merchant)
        }.toMutableList()
        if(placeholders.isEmpty())return emptyList()
        val pairs=mutableListOf<Pair<String,LedgerRecord>>()
        for(record in selected) {
            if(NotificationBillParser.isPlaceholderMerchant(record.bill.merchant))continue
            val provider=paymentProvider(record.capture) ?: continue
            val gross=record.bill.refund?.originalAmountCents ?: record.bill.amountCents ?: continue
            val matches=placeholders.filter { old ->
                paymentProvider(old.capture)==provider &&
                    old.bill.direction==record.bill.direction &&
                    old.bill.amountCents==gross &&
                    kotlin.math.abs(record.bill.occurredAt-old.bill.occurredAt)<=180_000L
            }
            val match=matches.singleOrNull() ?: continue
            placeholders.remove(match)
            pairs+=record.uid to match
        }
        return pairs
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
            val recordGross=if(document.paymentStatement) record.bill.refund?.originalAmountCents ?: record.bill.amountCents else record.bill.amountCents
            val identityMatches=keys.flatMap { byIdentity[it].orEmpty() }.distinctBy { it.uid }.filter { old ->
                val oldKeys=identities(old)
                (!document.paymentStatement || old.state==RecordState.POSTED || old.capture.source!=Source.NOTIFICATION) &&
                    keys.any { it in oldKeys } &&
                    (if(document.paymentStatement) old.bill.refund?.originalAmountCents ?: old.bill.amountCents else old.bill.amountCents)==recordGross &&
                    old.bill.direction==record.bill.direction &&
                    keys.none { key -> oldKeys.any { it.scope==key.scope && it.value!=key.value } }
            }
            val duplicate=identityMatches.any { old ->
                record.bill.refund==null || old.bill.refund?.refundedCents==record.bill.refund?.refundedCents
            }
            if(record.uid in uids || duplicate)return@mapNotNull null
            val refundConflict=identityMatches.isNotEmpty() && record.bill.refund!=null
            val nearby=postedByAmount[record.bill.direction to recordGross].orEmpty().any { old ->
                val oldKeys=identities(old)
                val conflicting=keys.any { key -> oldKeys.any { it.scope==key.scope && it.value!=key.value } }
                val merchant=MerchantNames.key(record.bill.merchant)
                !conflicting && merchant!=null && merchant !in setOf("未命名商户","未知商户","其他") &&
                    merchant==MerchantNames.key(old.bill.merchant) &&
                    kotlin.math.abs(record.bill.occurredAt-old.bill.occurredAt)<=120_000 &&
                    (old.bill.timeExplicit || old.capture.source==Source.OCR && DuplicateDetector.identityScope(old.capture)==DuplicateDetector.identityScope(record.capture))
            }
            val selected=when {
                refundConflict -> record.copy(state=RecordState.REVIEW,reason="该笔交易在账单中已有退款，请核对已记录的原账单")
                nearby && record.state==RecordState.POSTED && !record.excludedFromStats -> record.copy(state=RecordState.REVIEW,reason="疑似与已有账单重复，请核对交易时间")
                else -> record
            }
            uids.add(record.uid)
            index(selected)
            selected
        }
    }

    private fun generalRecord(f:Map<String,String>):LedgerRecord {
        fun field(key:String,max:Int=1024)=f.getValue(key).also { require(it.length<=max) { "$key 过长" } }
        require(field("币种").uppercase(Locale.ROOT) in setOf("CNY","RMB","人民币")) { "仅支持人民币" }
        val status=field("账单状态")
        require(status in setOf("已入账","不计收支")) { "仅支持已入账或不计收支账单" }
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
            state=RecordState.POSTED,note=field("备注",500),tags=tags-BillTags.LEGACY_REIMBURSEMENT,requiresReimbursement=reimbursement,excludedFromStats=status=="不计收支")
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
