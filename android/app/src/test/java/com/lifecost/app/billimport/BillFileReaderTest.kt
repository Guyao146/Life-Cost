package com.lifecost.app.billimport

import net.lingala.zip4j.io.outputstream.ZipOutputStream as EncryptedZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BillFileReaderTest {
    private val sheetPath = "xl/worksheets/sheet1.xml"
    private val sample = "示例,金额\n测试,12.30".toByteArray()

    @Test
    fun csvPreservesPreambleBlankLinesQuotedTextAndTrailingFields() {
        val csv = "\uFEFF说明行\r\n\r\n时间,备注,金额,\r\n" +
            " 早上 ,\"示例,\"\"第一行\"\"\r\n第二行\",1.20,\r晚上,\"\",\t002,"
        assertEquals(
            listOf(
                listOf("说明行"), listOf(""), listOf("时间", "备注", "金额", ""),
                listOf(" 早上 ", "示例,\"第一行\"\r\n第二行", "1.20", ""), listOf("晚上", "", "\t002", ""),
            ),
            read(csv.toByteArray()),
        )
    }

    @Test
    fun readsGb18030DirectlyAndInAnOrdinaryZipWithOtherFiles() {
        val csv = "支付宝示例\n类别,备注\n餐饮,示例\uD840\uDC00\n".toByteArray(Charset.forName("GB18030"))
        val expected = listOf(listOf("支付宝示例"), listOf("类别", "备注"), listOf("餐饮", "示例\uD840\uDC00"))
        assertEquals(expected, read(csv))
        val archive = zip("说明.txt" to sample, "__MACOSX/._数据.CSV" to sample, "账单/数据.CSV" to csv)
        assertEquals(expected, read(archive))
    }

    @Test
    fun xlsxResolvesSharedAndInlineRichTextWithSparseRowsAndColumns() {
        val sheet = """
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
              <row r="1"><c r="B1" t="s"><v>1</v></c><c t="s"><v>0</v></c></row>
              <row r="3">
                <c r="A3" s="2"><v>45220.5000</v></c>
                <c r="C3" t="inlineStr"><is><r><t>示例</t></r><r><t xml:space="preserve"> 店 </t></r></is></c>
                <c t="n"><v>012.30</v></c><c/><c t="str"><f>1+1</f><v>002</v></c>
              </row>
              <row><c r="AA4" t="inlineStr"><is><t>尾列</t></is></c></row>
            </sheetData></worksheet>
        """.trimIndent()
        val strings = """
            <x:sst xmlns:x="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <x:si><x:t>金额</x:t></x:si>
              <x:si><x:r><x:t>收</x:t></x:r><x:r><x:t>入&amp;支出</x:t></x:r><x:rPh><x:t>拼音</x:t></x:rPh></x:si>
            </x:sst>
        """.trimIndent()
        val workbook = zip(sheetPath to sheet.toByteArray(), "xl/sharedStrings.xml" to strings.toByteArray())
        val expected = listOf(
            listOf("", "收入&支出", "金额"), emptyList(), listOf("45220.5000", "", "示例 店 ", "012.30", "", "002"),
            List(26) { "" } + "尾列",
        )
        assertEquals(expected, read(workbook))
        assertEquals(expected, read(zip("目录/微信示例.XLSX" to workbook)))
    }

    @Test
    fun standardAndAesZipRequireTheRightPasswordAndDoNotModifyCallerKey() {
        val workbook = workbook("<c t=\"inlineStr\"><is><t>合成文本</t></is></c>")
        for (method in listOf(EncryptionMethod.ZIP_STANDARD, EncryptionMethod.AES)) {
            val csv = method == EncryptionMethod.ZIP_STANDARD
            val payload = if (csv) sample else workbook
            val archive = encrypted(if (csv) "示例.csv" else "示例.xlsx", payload, method)
            assertThrows(BillPasswordRequired::class.java) { read(archive) }
            val wrong = assertThrows(BillPasswordRequired::class.java) { read(archive, "wrong".toCharArray()) }
            assertNull(wrong.cause)
            assertNull(wrong.message)
            val key = "test-only".toCharArray()
            assertEquals(read(payload), read(archive, key))
            assertArrayEquals("test-only".toCharArray(), key)
        }
    }

    @Test
    fun rejectsInvalidContentWithoutExposingSourceDetails() {
        for (text in listOf("", "\u0000SENSITIVE", "a,\"SENSITIVE", "a,\"SENSITIVE\"b", "PK\u0003\u0004")) {
            reject(text.toByteArray())
        }
        reject(byteArrayOf(0xff.toByte()))
        reject(workbook("<c t=\"s\"><v>2</v></c>"))
        reject(zip(sheetPath to "<worksheet>SENSITIVE".toByteArray()))
        val error = assertThrows(IllegalArgumentException::class.java) {
            BillFileReader.read(object : InputStream() {
                override fun read(): Int = throw IllegalArgumentException("SENSITIVE")
            })
        }
        assertFalse(error.message.orEmpty().contains("SENSITIVE"))
        assertNull(error.cause)
    }

    @Test
    fun rejectsDtdInEitherWorkbookPartAndDeepXml() {
        val dtd = "<!DOCTYPE worksheet [<!ENTITY a 'SENSITIVE'>]>"
        val xml = "$dtd<worksheet><sheetData><row><c><v>&a;</v></c></row></sheetData></worksheet>"
        reject(zip(sheetPath to xml.toByteArray(Charsets.UTF_16)))
        val strings = "<!DOCTYPE sst SYSTEM 'urn:SENSITIVE'><sst><si><t>测试</t></si></sst>"
        val sheet = "<worksheet><sheetData><row><c t=\"s\"><v>0</v></c></row></sheetData></worksheet>"
        reject(zip(sheetPath to sheet.toByteArray(), "xl/sharedStrings.xml" to strings.toByteArray()))
        reject(workbook("<c><v>1</v></c>" + "<x>".repeat(60) + "</x>".repeat(60)))
    }

    @Test
    fun rejectsTraversalAmbiguityAndNestedArchives() {
        for (name in listOf("../SENSITIVE.csv", "a\\..\\SENSITIVE.csv", "/SENSITIVE.csv", "C:/SENSITIVE.csv")) {
            reject(zip(name to sample))
        }
        reject(zip("a.csv" to sample, "b.csv" to sample))
        reject(zip("a.txt" to sample))
        val inner = zip("a.csv" to sample)
        reject(zip("b.zip" to inner))
        reject(zip("b.xlsx" to inner))
        reject(zip("b.csv" to inner))
    }

    @Test
    fun limitsBytesRowsColumnsCellLengthAndEntryCount() {
        reject(ByteArray(8 * 1024 * 1024 + 1))
        reject("x\n".repeat(30_001).toByteArray())
        reject((",".repeat(128) + "x").toByteArray())
        reject("x".repeat(32_768).toByteArray())
        reject(workbook("<c r=\"XFD1\"><v>1</v></c>"))
        reject(workbook("<c><v>${"x".repeat(32_768)}</v></c>"))
        reject(zip("a.csv" to sample, *Array(128) { "$it.txt" to byteArrayOf() }))
    }

    @Test
    fun ignoredAttachmentsShareTheExpansionLimitEvenAfterTheBill() {
        val sink = ByteArrayOutputStream()
        ZipOutputStream(sink).use { out ->
            out.putNextEntry(ZipEntry("bill.csv"))
            out.write(sample)
            val block = ByteArray(8192)
            repeat(2) { i ->
                out.putNextEntry(ZipEntry("$i.bin"))
                repeat(12 * 128) { out.write(block) }
            }
        }
        reject(sink.toByteArray())
    }

    private fun read(bytes: ByteArray, password: CharArray? = null) = BillFileReader.read(bytes.inputStream(), password)

    private fun reject(bytes: ByteArray) {
        val error = assertThrows(IllegalArgumentException::class.java) { read(bytes) }
        val message = error.message.orEmpty()
        assertTrue(message.length in 1..40 && message.any { it in '\u4e00'..'\u9fff' })
        assertFalse(message.contains("SENSITIVE"))
        assertNull(error.cause)
    }

    private fun workbook(cells: String) = zip(
        sheetPath to "<worksheet><sheetData><row>$cells</row></sheetData></worksheet>".toByteArray(),
    )

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val sink = ByteArrayOutputStream()
        ZipOutputStream(sink).use { out ->
            for ((name, bytes) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return sink.toByteArray()
    }

    private fun encrypted(name: String, bytes: ByteArray, method: EncryptionMethod): ByteArray {
        val sink = ByteArrayOutputStream()
        EncryptedZipOutputStream(sink, "test-only".toCharArray()).use { out ->
            out.putNextEntry(ZipParameters().apply {
                fileNameInZip = name
                isEncryptFiles = true
                encryptionMethod = method
            })
            out.write(bytes)
            out.closeEntry()
        }
        return sink.toByteArray()
    }
}
