package net.ankio.ledger.data

import android.util.Xml
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.inputstream.ZipInputStream
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PushbackInputStream

internal object PaymentBillFile {
    class PasswordRequired(val retry:Boolean):Exception()

    fun read(source:InputStream,password:CharArray?=null):LedgerCsvImport.Document {
        val input=PushbackInputStream(source,4)
        val signature=ByteArray(4)
        var count=0
        while(count<signature.size) {
            val size=input.read(signature,count,signature.size-count)
            if(size<=0)break
            count+=size
        }
        input.unread(signature,0,count)
        if(!signature.contentEquals(byteArrayOf(80,75,3,4)))return LedgerCsvImport.read(input)
        val raw=bounded(input,LedgerCsvImport.MAX_BYTES)
        val files=unpack(raw,password)
        if("xl/workbook.xml" in files || files.keys.any { it.startsWith("xl/worksheets/") && it.endsWith(".xml") })return spreadsheet(files)
        val bill=files.entries.filter { (name,_) -> name.endsWith(".csv") || name.endsWith(".xlsx") }.singleOrNull()
            ?: throw IllegalArgumentException("ZIP 中须包含一份 CSV 或 XLSX 账单")
        return if(bill.key.endsWith(".csv"))LedgerCsvImport.read(bill.value.inputStream())
        else spreadsheet(unpack(bill.value,null))
    }

    private fun normalizePath(raw:String):String {
        var path=raw.replace('\\','/')
        while(path.startsWith("./") || path.startsWith("/")) {
            path=if(path.startsWith("./"))path.substring(2) else path.substring(1)
        }
        require(".." !in path.split('/')) { "ZIP 包含非法路径" }
        return path.lowercase(java.util.Locale.ROOT)
    }

    private fun unpack(raw:ByteArray,password:CharArray?):Map<String,ByteArray> {
        val files=mutableMapOf<String,ByteArray>()
        var remaining=24*1024*1024
        try {
            ZipInputStream(raw.inputStream(),password,java.nio.charset.Charset.forName("GB18030")).use { archive ->
                var entries=0
                while(true) {
                    val entry=archive.nextEntry ?: break
                    require(++entries<=128) { "ZIP 内文件过多" }
                    val name=normalizePath(entry.fileName)
                    val needed=!entry.isDirectory && (name.endsWith(".csv") || name.endsWith(".xlsx") ||
                        name in setOf("xl/workbook.xml","xl/_rels/workbook.xml.rels","xl/sharedstrings.xml") ||
                        name.startsWith("xl/worksheets/") && name.endsWith(".xml"))
                    val data=bounded(archive,remaining,keep=needed) { remaining-=it }
                    if(needed) {
                        require(files.put(name,data)==null) { "ZIP 中存在重复文件名" }
                    }
                }
            }
        } catch(error:ZipException) {
            if(error.type==ZipException.Type.WRONG_PASSWORD ||
                password==null && error.message.orEmpty().contains("password",true))throw PasswordRequired(password!=null)
            throw IllegalArgumentException("ZIP 无法读取，请检查文件和密码")
        }
        return files
    }

    private fun bounded(input:InputStream,limit:Int,keep:Boolean=true,onSize:(Int)->Unit={}):ByteArray {
        val output=ByteArrayOutputStream()
        val buffer=ByteArray(8192)
        var size=0
        while(true) {
            val count=input.read(buffer)
            if(count<0)break
            size+=count
            require(size<=limit) { "账单文件过大，请分批导入" }
            if(keep)output.write(buffer,0,count)
        }
        onSize(size)
        return output.toByteArray()
    }

    private fun resolveSheet(files:Map<String,ByteArray>):Pair<ByteArray,Boolean> {
        val workbook=files["xl/workbook.xml"]
        val rels=files["xl/_rels/workbook.xml.rels"]
        var date1904=false
        if(workbook!=null) {
            var firstRelId:String?=null
            parse(workbook) { xml ->
                if(xml.name=="workbookPr") {
                    val v=xml.getAttributeValue(null,"date1904")
                    if(v=="1" || v.equals("true",ignoreCase=true))date1904=true
                } else if(xml.name=="sheet" && firstRelId==null) {
                    firstRelId=xml.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships","id")
                        ?: (0 until xml.attributeCount).firstOrNull { xml.getAttributeName(it).let { name -> name=="id" || name.endsWith(":id") } }?.let(xml::getAttributeValue)
                }
            }
            if(firstRelId!=null && rels!=null) {
                var target:String?=null
                parse(rels) { xml ->
                    if(xml.name=="Relationship" && target==null && xml.getAttributeValue(null,"Id")==firstRelId) {
                        target=xml.getAttributeValue(null,"Target")
                    }
                }
                val resolved=target?.let { raw ->
                    val clean=normalizePath(raw)
                    if(clean.startsWith("xl/"))clean else normalizePath("xl/$clean")
                }
                if(resolved!=null)files[resolved]?.let { return it to date1904 }
            }
        }
        val fallback=files["xl/worksheets/sheet1.xml"]
            ?: files.entries.filter { it.key.startsWith("xl/worksheets/") && it.key.endsWith(".xml") }
                .minByOrNull { it.key }?.value
            ?: throw IllegalArgumentException("XLSX 缺少账单工作表")
        return fallback to date1904
    }

    private fun spreadsheet(files:Map<String,ByteArray>):LedgerCsvImport.Document {
        val strings=mutableListOf<String>()
        files["xl/sharedstrings.xml"]?.let { bytes ->
            parse(bytes) { xml ->
                if(xml.name=="si") {
                    require(strings.size<200_000) { "XLSX 字符串过多" }
                    strings.add(textIn(xml,"t"))
                }
            }
        }
        val rows=mutableListOf<List<String>>()
        val (sheet,date1904)=resolveSheet(files)
        var row:MutableList<String>?=null
        var expanded=0L
        val cellReference=Regex("([A-Z]{1,2})[0-9]+")
        parse(sheet) { xml ->
            when(xml.name) {
                "row" -> {
                    require(rows.size<50_101) { "最多导入 50000 笔，请分批导入" }
                    row=mutableListOf<String>().also(rows::add)
                }
                "c" -> {
                    val cells=row ?: throw IllegalArgumentException("XLSX 单元格不在行内")
                    val reference=xml.getAttributeValue(null,"r")
                    val letters=reference?.let { cellReference.matchEntire(it)?.groupValues?.get(1) }
                    val column=if(reference==null)cells.size else requireNotNull(letters) { "XLSX 列引用无效" }
                        .fold(0) { index,letter -> index*26+(letter-'A'+1) }-1
                    require(column in cells.size until 64) { "XLSX 列数过多或顺序无效" }
                    val type=xml.getAttributeValue(null,"t")
                    val value=textIn(xml,if(type=="inlineStr")"t" else "v")
                    val decoded=when(type) {
                        "s" -> value.toIntOrNull()?.let(strings::getOrNull) ?: throw IllegalArgumentException("XLSX 字符串引用无效")
                        "e" -> ""
                        else -> value
                    }
                    expanded+=decoded.length
                    require(expanded<=LedgerCsvImport.MAX_BYTES) { "XLSX 内容过多，请分批导入" }
                    while(cells.size<column)cells.add("")
                    cells.add(decoded)
                }
            }
        }
        return LedgerCsvImport.readRows(rows.filter { rowCells -> rowCells.any(String::isNotBlank) },spreadsheet=true,date1904=date1904)
    }

    private fun parse(bytes:ByteArray,onTag:(XmlPullParser)->Unit) {
        val xml=Xml.newPullParser()
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL,false)
        xml.setInput(bytes.inputStream(),null)
        while(true)when(xml.nextToken()) {
            XmlPullParser.END_DOCUMENT -> return
            XmlPullParser.DOCDECL -> throw IllegalArgumentException("XLSX 包含不支持的 XML 声明")
            XmlPullParser.START_TAG -> onTag(xml)
        }
    }

    private fun textIn(xml:XmlPullParser,tag:String):String {
        val depth=xml.depth
        var hasFormula=false
        var hasCachedValue=false
        return buildString {
            while(true)when(xml.next()) {
                XmlPullParser.END_DOCUMENT -> throw IllegalArgumentException("XLSX 内容不完整")
                XmlPullParser.END_TAG -> if(xml.depth==depth)break
                XmlPullParser.START_TAG -> {
                    if(xml.name=="rPh") skipSubtree(xml)
                    else if(xml.name=="f")hasFormula=true
                    else if(xml.name==tag) {
                        val value=xml.nextText()
                        if(value.isNotEmpty())hasCachedValue=true
                        append(value)
                    }
                    require(length<=32_768) { "XLSX 单元格过长" }
                }
            }
            require(!hasFormula || hasCachedValue) { "账单 XLSX 包含未计算的公式，请先另存为数值或导入原始文件" }
        }
    }

    private fun skipSubtree(xml:XmlPullParser) {
        val targetDepth=xml.depth
        while(true)when(xml.next()) {
            XmlPullParser.END_DOCUMENT -> throw IllegalArgumentException("XLSX 内容不完整")
            XmlPullParser.END_TAG -> if(xml.depth==targetDepth)return
        }
    }
}
