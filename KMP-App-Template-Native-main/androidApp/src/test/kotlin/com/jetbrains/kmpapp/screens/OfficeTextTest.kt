package com.jetbrains.kmpapp.screens

import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfficeTextTest {
    @get:Rule val temp = TemporaryFolder()
    private fun read(ext: String, vararg parts: Pair<String, String>): String {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            parts.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return OfficeText.read(file, ext)
    }

    @Test fun readsParagraphsAndSlideOrder() {
        assertEquals("第一行\n第二行", read("docx", "word/document.xml" to
            "<w:doc xmlns:w='word'><w:p><w:t>第一行</w:t></w:p><w:p><w:t>第二行</w:t></w:p></w:doc>"))
        assertEquals("文字", read("odt", "content.xml" to "<p><span>文字</span></p>"))
        val slides = read("pptx", "ppt/slides/slide10.xml" to "<t>Later</t>", "ppt/slides/slide2.xml" to "<t>First</t>")
        assertTrue(slides.indexOf("First") in 0 until slides.indexOf("Later"))
    }

    @Test fun readsSharedAndCachedValues() {
        val cells = read("xlsx", "xl/sharedStrings.xml" to "<sst><si><t>名称</t></si></sst>",
            "xl/worksheets/sheet1.xml" to "<row><c t='s'><v>0</v></c><c><v>123</v></c></row>")
        assertTrue(cells.contains("名称\t123"))
    }

    @Test fun boundedAndNoDocumentType() {
        assertThrows(IllegalArgumentException::class.java) {
            read("docx", "word/document.xml" to "<!DOCTYPE doc><doc/>")
        }
        val text = read("docx", "word/document.xml" to "<t>" + "x".repeat(140000) + "</t>")
        assertTrue(text.endsWith("（已截断）"))
        assertTrue(text.length < 121000)
    }
}
