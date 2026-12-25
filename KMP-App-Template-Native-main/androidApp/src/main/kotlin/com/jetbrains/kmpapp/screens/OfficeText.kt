package com.jetbrains.kmpapp.screens

import java.io.File
import java.io.StringReader
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/** 只在内存中读取已知正文条目，不展开文件、执行宏、刷新公式或加载外部资源。 */
internal object OfficeText {
    private const val LIMIT = 120_000
    private const val XML_LIMIT = 8 * 1024 * 1024
    private val parts = Regex("(ppt/slides/slide|xl/worksheets/sheet)([0-9]+)\\.xml")

    fun read(file: File, extension: String): String = ZipFile(file).use { zip ->
        require(zip.size() <= 4096)
        val output = StringBuilder()
        val strings = mutableListOf<String>()
        var bytesLeft = XML_LIMIT
        fun parse(name: String) {
            val entry = zip.getEntry(name) ?: return
            require(entry.size in 1L..bytesLeft.toLong())
            val raw = ByteArray(entry.size.toInt())
            zip.getInputStream(entry).use { stream ->
                java.io.DataInputStream(stream).readFully(raw)
                require(stream.read() < 0)
            }
            bytesLeft -= raw.size
            val xml = raw.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            require("<!DOCTYPE" !in xml && "<!ENTITY" !in xml && '\u0000' !in xml)
            val shared = name == "xl/sharedStrings.xml"
            val isOdf = name == "content.xml"
            val handler = object : DefaultHandler() {
                private var depth = 0
                private var inText = 0
                private var indexed = false
                private val value = StringBuilder()
                private val sharedText = StringBuilder()

                override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                    throw IllegalArgumentException("外部资源不可用")

                override fun startElement(uri: String, local: String, name: String, attrs: Attributes) {
                    require(++depth <= 128)
                    when (local) {
                        "c" -> indexed = attrs.getValue("t") == "s"
                        "t", "v" -> { value.clear(); inText++ }
                        "p", "h" -> if (isOdf) { value.clear(); inText++ }
                        "si" -> sharedText.clear()
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inText > 0 && value.length < LIMIT) value.append(ch, start, minOf(length, LIMIT - value.length))
                }

                override fun endElement(uri: String, local: String, name: String) {
                    depth--
                    if (output.length >= LIMIT) return
                    if (local == "t" || local == "v" || (isOdf && (local == "p" || local == "h"))) {
                        inText--
                        if (shared) sharedText.append(value)
                        else if (local == "v" && indexed) output.append(strings.getOrNull(value.toString().toIntOrNull() ?: -1).orEmpty())
                        else output.append(value)
                    }
                    when (local) {
                        "si" -> if (shared) { require(strings.size < 50000); strings.add(sharedText.toString()) }
                        "row", "p", "h", "table-row", "br" -> output.append('\n')
                        "c", "tc", "tab", "table-cell" -> output.append('\t')
                    }
                }
            }
            SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
                .parse(InputSource(StringReader(xml)), handler)
        }

        when (extension) {
            "docx" -> parse("word/document.xml")
            "odt", "ods", "odp" -> parse("content.xml")
            "xlsx", "pptx" -> {
                val sheets = extension == "xlsx"
                if (sheets) parse("xl/sharedStrings.xml")
                val names = zip.entries().asSequence().mapNotNull { parts.matchEntire(it.name) }
                    .filter { it.value.startsWith(if (sheets) "xl/" else "ppt/") }
                    .sortedBy { it.groupValues[2].toIntOrNull() }.take(100)
                for (match in names) {
                    if (output.length >= LIMIT) break
                    output.append(if (sheets) "\n工作表 " else "\n幻灯片 ").append(match.groupValues[2]).append('\n')
                    parse(match.value)
                }
            }
        }
        check(output.isNotBlank())
        if (output.length >= LIMIT) output.take(LIMIT).toString() + "\n…（已截断）" else output.toString().trim()
    }
}
