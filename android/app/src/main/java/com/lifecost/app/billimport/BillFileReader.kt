package com.lifecost.app.billimport

import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.inputstream.ZipInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

internal class BillPasswordRequired : Exception()

private class InvalidBill(val hint: String) : Exception()

internal fun checkBillLimit(ok: Boolean) {
    if (!ok) throw InvalidBill("账单大小或行列数超出限制")
}

/** 两种格式共用的上限，包括稀疏坐标补出的空格和反复引用的共享文本。 */
internal class BillTable {
    companion object {
        const val MAX_CELL_CHARS = 32_767
        const val MAX_CELLS = 300_000
    }

    val rows = ArrayList<List<String>>()
    private var row = ArrayList<String>()
    private var cells = 0
    private var chars = 0

    fun startRow(number: Int = rows.size + 1) {
        require(number > rows.size)
        checkBillLimit(number <= 30_000)
        while (rows.size < number - 1) rows.add(emptyList())
        row = ArrayList()
        rows.add(row)
    }

    fun add(value: String, column: Int = row.size + 1) {
        require(column > row.size)
        checkBillLimit(column <= 128 && value.length <= MAX_CELL_CHARS)
        cells += column - row.size
        chars += value.length
        checkBillLimit(cells <= MAX_CELLS && chars <= 8 * 1024 * 1024)
        while (row.size < column - 1) row.add("")
        row.add(value)
    }
}

internal object BillFileReader {
    private const val MIB = 1024 * 1024
    private const val SHEET = "xl/worksheets/sheet1.xml"
    private const val STRINGS = "xl/sharedstrings.xml"

    /** 只借用输入流和调用方的密码，失败时不传出含文件名或原文的底层异常。 */
    fun read(input: InputStream, password: CharArray? = null): List<List<String>> {
        val key = password?.copyOf()
        try {
            val bytes = ByteBudget(8 * MIB).read(input)
            val rows = if (bytes.isZip()) Archive().read(bytes, key) else csv(bytes)
            if (rows.none { row -> row.any { it.isNotBlank() } }) throw InvalidBill("账单内容为空")
            return rows
        } catch (e: ZipException) {
            if (e.type == ZipException.Type.WRONG_PASSWORD) throw BillPasswordRequired()
            throw IllegalArgumentException("压缩包损坏或格式不支持")
        } catch (e: InvalidBill) {
            throw IllegalArgumentException(e.hint)
        } catch (_: Exception) {
            throw IllegalArgumentException("无法读取账单，请检查文件格式")
        } finally {
            key?.fill('\u0000')
        }
    }

    private fun ByteArray.isZip() = size >= 4 && this[0] == 0x50.toByte() && this[1] == 0x4b.toByte() &&
        this[2] == 3.toByte() && this[3] == 4.toByte()

    private class ByteBudget(private var remaining: Int) {
        private val buffer = ByteArray(8192)

        fun read(input: InputStream, keep: Boolean = true): ByteArray {
            val out = ByteArrayOutputStream()
            var size = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(count > 0)
                remaining -= count
                size += count
                checkBillLimit(remaining >= 0 && size <= 16 * MIB)
                if (keep) out.write(buffer, 0, count)
            }
            return out.toByteArray()
        }
    }

    /** 外层 ZIP 与内层 XLSX 共用额度。逐项读到 EOF 校验完整性，跳过的附件也计入。 */
    private class Archive {
        private val expanded = ByteBudget(24 * MIB)
        private var entries = 0

        fun read(bytes: ByteArray, password: CharArray?, workbookOnly: Boolean = false): List<List<String>> {
            require(bytes.isZip())
            var sheet: ByteArray? = null
            var strings: ByteArray? = null
            var bill: ByteArray? = null
            var isWorkbook = false
            ZipInputStream(bytes.inputStream(), password).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    checkBillLimit(++entries <= 128 && entry.fileName.length <= 1024)
                    val path = entry.fileName.replace('\\', '/').lowercase()
                    require(!path.startsWith('/') && ':' !in path && '\u0000' !in path && ".." !in path.split('/'))
                    val metadata = path.startsWith("__macosx/") || path.substringAfterLast('/').startsWith("._")
                    when {
                        entry.isDirectory || metadata -> expanded.read(zip, keep = false)
                        path == SHEET -> {
                            require(sheet == null)
                            sheet = expanded.read(zip)
                        }
                        path == STRINGS -> {
                            require(strings == null)
                            strings = expanded.read(zip)
                        }
                        path.endsWith(".csv") || path.endsWith(".xlsx") -> {
                            require(!workbookOnly)
                            if (bill != null) throw InvalidBill("压缩包内请只保留一份账单")
                            isWorkbook = path.endsWith(".xlsx")
                            bill = expanded.read(zip)
                        }
                        path.endsWith(".zip") -> throw InvalidBill("不支持多层压缩包")
                        else -> expanded.read(zip, keep = false)
                    }
                }
            }
            sheet?.let {
                require(bill == null)
                return XlsxReader.read(it, strings)
            }
            val content = bill ?: throw InvalidBill("未找到可读取的账单")
            if (isWorkbook) return read(content, password, workbookOnly = true)
            require(!content.isZip())
            return csv(content)
        }
    }

    private fun csv(bytes: ByteArray): List<List<String>> {
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        } catch (_: CharacterCodingException) {
            Charset.forName("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes))
        }
        val table = BillTable()
        val field = StringBuilder()
        var i = if (text.firstOrNull() == '\uFEFF') 1 else 0
        while (i < text.length) {
            table.startRow()
            var separator: Char?
            do {
                field.setLength(0)
                var quoted = text.getOrNull(i) == '"'
                if (quoted) i++
                while (i < text.length) {
                    val ch = text[i]
                    if (!quoted && (ch == ',' || ch == '\r' || ch == '\n')) break
                    i++
                    if (quoted && ch == '"') {
                        if (text.getOrNull(i) != '"') {
                            quoted = false
                            break
                        }
                        i++
                    }
                    require(ch >= ' ' || ch == '\t' || ch == '\r' || ch == '\n')
                    checkBillLimit(field.length < BillTable.MAX_CELL_CHARS)
                    field.append(ch)
                }
                require(!quoted)
                table.add(field.toString())
                separator = text.getOrNull(i++)
            } while (separator == ',')
            require(separator == null || separator == '\r' || separator == '\n')
            if (separator == '\r' && text.getOrNull(i) == '\n') i++
        }
        return table.rows
    }
}
