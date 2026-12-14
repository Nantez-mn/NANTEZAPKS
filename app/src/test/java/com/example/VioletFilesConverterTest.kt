package com.example

import com.example.converter.ConversionCatalog
import com.example.converter.ConversionFormat
import com.example.converter.DocumentEditorEngine
import com.example.converter.DocxBlock
import com.example.converter.DocxRun
import com.example.converter.EditableWordBlock
import com.example.converter.OoxmlBuilders
import com.example.util.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class VioletFilesConverterTest {

    @Test
    fun `docx write and read roundtrip preserves headings paragraphs and tables`() {
        val dir = createTempDirectory("violet_test").toFile()
        val outFile = File(dir, "roundtrip_test.docx")
        val blocks = listOf(
            DocxBlock.Heading(1, "Quarterly Invoice"),
            DocxBlock.Paragraph(listOf(DocxRun("Total due: ", bold = true), DocxRun("$420.00"))),
            DocxBlock.Table(listOf(listOf("Item", "Qty"), listOf("Design", "2")))
        )

        OoxmlBuilders.writeDocx(blocks, outFile)
        assertTrue(outFile.exists() && outFile.length() > 500)

        val parsed = OoxmlBuilders.readDocx(outFile)
        assertTrue(parsed.any { it is DocxBlock.Heading && it.text == "Quarterly Invoice" })
        assertTrue(parsed.any { it is DocxBlock.Paragraph && it.runs.joinToString("") { r -> r.text }.contains("$420.00") })
        assertTrue(parsed.any { it is DocxBlock.Table && it.rows.size == 2 })
        dir.deleteRecursively()
    }

    @Test
    fun `xlsx write and read roundtrip preserves spreadsheet rows`() {
        val dir = createTempDirectory("violet_xlsx").toFile()
        val outFile = File(dir, "sheet_test.xlsx")
        val rows = listOf(
            listOf("Name", "Amount"),
            listOf("Server", "125.5"),
            listOf("Storage", "40")
        )

        OoxmlBuilders.writeXlsx(rows, outFile)
        assertTrue(outFile.exists() && outFile.length() > 500)

        val parsed = OoxmlBuilders.readXlsx(outFile)
        assertEquals(3, parsed.size)
        assertEquals("Name", parsed[0][0])
        assertEquals("125.5", parsed[1][1])
        dir.deleteRecursively()
    }

    @Test
    fun `document editor engine saves edited word docx and spreadsheet xlsx and csv`() {
        val dir = createTempDirectory("violet_editor").toFile()
        val docxFile = File(dir, "edited_report.docx")
        val blocks = listOf(
            EditableWordBlock.Heading(1L, 1, "Edited Title"),
            EditableWordBlock.Paragraph(2L, "Updated paragraph body", bold = true),
            EditableWordBlock.Paragraph(3L, "Bullet point", isBullet = true),
            EditableWordBlock.Table(4L, listOf(listOf("Task", "Status"), listOf("Review", "Done")))
        )

        DocumentEditorEngine.saveWordDocx(blocks, docxFile)
        val reloaded = DocumentEditorEngine.fromDocxBlocks(OoxmlBuilders.readDocx(docxFile))
        assertEquals(4, reloaded.size)
        assertEquals("Edited Title", (reloaded[0] as EditableWordBlock.Heading).text)
        assertTrue((reloaded[1] as EditableWordBlock.Paragraph).bold)
        assertTrue((reloaded[2] as EditableWordBlock.Paragraph).isBullet)
        assertEquals("Done", (reloaded[3] as EditableWordBlock.Table).rows[1][1])

        val xlsxFile = File(dir, "edited_sheet.xlsx")
        val sheetRows = listOf(listOf("Product", "Price"), listOf("Pro Plan", "29.99"))
        DocumentEditorEngine.saveSpreadsheet(sheetRows, xlsxFile)
        val reloadedSheet = OoxmlBuilders.readXlsx(xlsxFile)
        assertEquals("Pro Plan", reloadedSheet[1][0])
        assertEquals("29.99", reloadedSheet[1][1])

        val csvFile = File(dir, "edited_sheet.csv")
        DocumentEditorEngine.saveSpreadsheet(listOf(listOf("City, State", "Pop"), listOf("Austin", "980000")), csvFile)
        val csvText = csvFile.readText()
        assertTrue(csvText.contains("\"City, State\",Pop"))

        dir.deleteRecursively()
    }

    @Test
    fun `conversion catalog supports pdf to docx and docx to pdf and all major formats`() {
        val pdfTargets = ConversionCatalog.availableTargetsFor("pdf").map { it.target }
        assertTrue(pdfTargets.contains(ConversionFormat.DOCX))
        assertTrue(pdfTargets.contains(ConversionFormat.TXT))
        assertTrue(pdfTargets.contains(ConversionFormat.PNG))

        val docxTargets = ConversionCatalog.availableTargetsFor("docx").map { it.target }
        assertTrue(docxTargets.contains(ConversionFormat.PDF))
        assertTrue(docxTargets.contains(ConversionFormat.MD))
        assertTrue(docxTargets.contains(ConversionFormat.HTML))

        val csvTargets = ConversionCatalog.availableTargetsFor("csv").map { it.target }
        assertTrue(csvTargets.contains(ConversionFormat.XLSX))
        assertTrue(csvTargets.contains(ConversionFormat.JSON))

        val mp4Targets = ConversionCatalog.availableTargetsFor("mp4").map { it.target }
        assertTrue(mp4Targets.contains(ConversionFormat.M4A))
        assertTrue(mp4Targets.contains(ConversionFormat.ZIP))
    }

    @Test
    fun `file utils formats sizes and infers mime types accurately`() {
        assertEquals("1.5 KB", FileUtils.formatFileSize(1536L))
        assertEquals("application/pdf", FileUtils.inferMimeType("report.pdf"))
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            FileUtils.inferMimeType("contract.docx")
        )
    }
}
