package com.lifecost.app.billimport

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import javax.xml.parsers.SAXParserFactory

/** 仅取 sheet1 的原始值。先读共享文本，不依赖 ZIP 内各部件的顺序。 */
internal object XlsxReader {
    fun read(sheet: ByteArray, strings: ByteArray?): List<List<String>> {
        val shared = ArrayList<String>()
        if (strings != null) parse(strings, PartHandler(shared))
        val table = BillTable()
        parse(sheet, PartHandler(shared, table))
        return table.rows
    }

    private fun parse(bytes: ByteArray, handler: PartHandler) {
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        val reader = factory.newSAXParser().xmlReader
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        // Android 的 SAX 不支持 Xerces 的 disallow-doctype-decl，用词法回调拒绝整个 DTD。
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        reader.contentHandler = handler
        reader.entityResolver = handler
        reader.errorHandler = handler
        reader.parse(InputSource(bytes.inputStream()))
    }

    private class PartHandler(
        private val shared: MutableList<String>,
        private val table: BillTable? = null,
    ) : DefaultHandler2() {
        private val path = ArrayList<String>()
        private val text = StringBuilder()
        private var collecting = false
        private var cellType: String? = null
        private var column: Int? = null

        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw SAXException()
        }

        override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource {
            throw SAXException()
        }

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            checkBillLimit(path.size < 48 && attributes.length <= 128)
            require(!collecting)
            val parent = path.lastOrNull()
            if (parent == null) require(localName == if (table == null) "sst" else "worksheet")
            when (localName) {
                "si" -> {
                    require(table == null && parent == "sst")
                    checkBillLimit(shared.size < BillTable.MAX_CELLS)
                    text.setLength(0)
                }
                "row" -> {
                    require(table != null && parent == "sheetData")
                    table.startRow(attributes.getValue("r")?.toInt() ?: (table.rows.size + 1))
                }
                "c" -> {
                    require(table != null && parent == "row")
                    column = attributes.getValue("r")?.let { columnNumber(it, table.rows.size) }
                    cellType = attributes.getValue("t")
                    text.setLength(0)
                }
                // 富文本的多个 r/t 依次拼接，忽略 rPh/t 注音和公式本身。
                "t" -> collecting = (table == null || cellType == "inlineStr") &&
                    (parent == "si" || parent == "is" || parent == "r")
                "v" -> collecting = parent == "c" && cellType != "inlineStr"
            }
            path.add(localName)
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (!collecting) return
            checkBillLimit(text.length + length <= BillTable.MAX_CELL_CHARS)
            text.append(ch, start, length)
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            path.removeAt(path.lastIndex)
            when (localName) {
                "t", "v" -> collecting = false
                "si" -> shared.add(text.toString())
                "c" -> {
                    val row = requireNotNull(table)
                    val raw = text.toString()
                    val value = if (cellType == "s" && raw.isNotEmpty()) shared[raw.trim().toInt()] else raw
                    val index = column
                    if (index == null) row.add(value) else row.add(value, index)
                }
            }
        }

        private fun columnNumber(reference: String, row: Int): Int {
            require(reference.length in 2..10)
            val letters = reference.takeWhile { it in 'A'..'Z' }
            require(letters.length in 1..3 && reference.substring(letters.length).toInt() == row)
            return letters.fold(0) { n, ch -> n * 26 + (ch - 'A' + 1) }
        }
    }
}
