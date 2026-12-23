package com.nearexpiry.manager

import com.nearexpiry.manager.data.bluetooth.ProjectTransferModel
import com.nearexpiry.manager.data.bluetooth.ProjectTransferProject
import com.nearexpiry.manager.data.bluetooth.toEntity
import com.nearexpiry.manager.data.bluetooth.toTransferItem
import com.nearexpiry.manager.data.bluetooth.validate
import com.nearexpiry.manager.data.local.entity.ExpiryItemEntity
import com.nearexpiry.manager.data.local.entity.toBinEntity
import com.nearexpiry.manager.data.local.entity.toItemEntity
import com.nearexpiry.manager.domain.model.ExpiryItem
import com.nearexpiry.manager.utils.CompanyReportBuilder
import com.nearexpiry.manager.utils.DamageReportExcel
import com.nearexpiry.manager.utils.ExpiryDateUtils
import com.nearexpiry.manager.utils.JsonBackup
import com.nearexpiry.manager.utils.RecheckTemplateWorkbook
import com.nearexpiry.manager.utils.StockProjectClassifier
import com.nearexpiry.manager.utils.XlsxReportReader
import com.nearexpiry.manager.utils.normalizeAsciiDigits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class AuditRegressionTest {

    @Test
    fun digitNormalizer_convertsArabicAndEasternArabicDigits() {
        assertEquals("1234567890.5", "١٢٣٤٥٦٧٨٩٠.5".normalizeAsciiDigits())
        assertEquals("9876543210", "۹۸۷۶۵۴۳۲۱۰".normalizeAsciiDigits())
    }

    @Test
    fun expiryDateUtils_strictModeRejectsImpossibleDates() {
        assertNull(ExpiryDateUtils.fromCsvDate("31-Apr-26"))
        assertNull(ExpiryDateUtils.fromCsvDate("29-Feb-26"))
        assertEquals("2028-02-29", ExpiryDateUtils.fromCsvDate("29-Feb-28"))
    }

    @Test
    fun recycleBinEntity_preservesDamageMetadataAndDisplayOrder() {
        val original = ExpiryItemEntity(
            id = 42L,
            barcode = "123456",
            expiryDate = "",
            quantity = 3.0,
            createdAt = 100L,
            updatedAt = 200L,
            projectId = 5L,
            displayOrder = 17L,
            damageReason = "Broken",
            cartonNumber = "12"
        )
        val restored = original.toBinEntity("Damage 1", 300L).toItemEntity(5L)
        assertEquals(17L, restored.displayOrder)
        assertEquals("Broken", restored.damageReason)
        assertEquals("12", restored.cartonNumber)
    }

    @Test
    fun projectTransferModel_preservesDamageFieldsAndRejectsNonFiniteQty() {
        val entity = ExpiryItemEntity(
            barcode = "123",
            expiryDate = "2027-01-01",
            quantity = 2.5,
            createdAt = 1L,
            updatedAt = 2L,
            projectId = 1L,
            damageReason = "Defrost",
            cartonNumber = "7"
        )
        val roundTripped = entity.toTransferItem().toEntity(9L)
        assertEquals("Defrost", roundTripped.damageReason)
        assertEquals("7", roundTripped.cartonNumber)

        val badModel = ProjectTransferModel(
            sourceProjectId = 1L,
            project = ProjectTransferProject("P1", "#FFFFFF", 1L, false, false),
            items = listOf(entity.toTransferItem().copy(quantity = Double.NaN))
        )
        assertTrue(badModel.validate().isFailure)
    }

    @Test
    fun jsonBackup_isAllProjectsBackup_ignoresQuotedWordsInItemNames() {
        val singleProject = """{"version":1,"project":{"name":"Test"},"items":[{"productName":"my \"projects\" item"}]}"""
        assertFalse(JsonBackup.isAllProjectsBackup(singleProject))
        val allProjects = """{"version":1,"type":"all_projects","projects":[]}"""
        assertTrue(JsonBackup.isAllProjectsBackup(allProjects))
    }

    @Test
    fun damageReportExcel_contiguousCartonRangesNeverMergeAcrossDifferentCartons() {
        fun item(id: Long, carton: String) = ExpiryItem(
            id = id, barcode = "B$id", expiryDate = "", quantity = 1.0,
            createdAt = id, updatedAt = id, projectId = 1L, cartonNumber = carton
        )
        val items = listOf(item(1, "A"), item(2, "B"), item(3, "A"), item(4, "A"))
        assertEquals(listOf(2 to 3), DamageReportExcel.contiguousCartonRanges(items))
    }

    @Test
    fun damageReportExcel_writesNumericQtyAndEscapesControlChars() {
        val out = ByteArrayOutputStream()
        DamageReportExcel.write(
            out = out,
            items = listOf(
                ExpiryItem(
                    id = 1L, barcode = "111", expiryDate = "", quantity = 5.0,
                    createdAt = 1L, updatedAt = 1L, projectId = 1L,
                    productName = "Juice\u0007 'Fresh' & Cold",
                    damageReason = "Broken", cartonNumber = "1"
                )
            ),
            projectName = "Damage Test"
        )
        val entries = unzip(out.toByteArray())
        val sheet = entries.getValue("xl/worksheets/sheet1.xml").toString(Charsets.UTF_8)
        assertTrue(sheet.contains("<c r=\"H3\" s=\"2\"><v>5</v></c>"))
        assertTrue(sheet.contains("&apos;Fresh&apos; &amp; Cold"))
        assertFalse(sheet.contains("\u0007"))
        assertTrue(sheet.contains("Storekeeper"))
    }

    @Test
    fun companyReportBuilder_formatsMultiYearRangeWithYears() {
        val months = setOf(
            CompanyReportBuilder.YearMonth(2026, 11),
            CompanyReportBuilder.YearMonth(2026, 12),
            CompanyReportBuilder.YearMonth(2027, 1)
        )
        assertEquals(
            "Near Expiry Form Branch A (Month Of 11/2026, 12/2026 & 01/2027)",
            CompanyReportBuilder.title("Branch A", months)
        )
        assertEquals(
            "Near_Expiry_101_11-2026,12-2026 & 01-2027.xlsx",
            CompanyReportBuilder.fileName("101", months)
        )
    }

    @Test
    fun stockProjectClassifier_excludesDamageProjects() {
        assertFalse(StockProjectClassifier.isStockProject(true, "Damage Stock"))
        assertFalse(StockProjectClassifier.isStockProject(false, "Damage Recheck"))
        assertTrue(StockProjectClassifier.isStockProject(false, "Stock Check 2026"))
    }

    @Test
    fun recheckTemplateWorkbook_prefersPosCodeHandlesSelfClosingRowAndDropsCalcChain() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("[Content_Types].xml"))
            zip.write("""<?xml version="1.0"?><Types><Override PartName="/xl/calcChain.xml" ContentType="application/xml"/></Types>""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("xl/_rels/workbook.xml.rels"))
            zip.write("""<?xml version="1.0"?><Relationships><Relationship Id="rId9" Target="calcChain.xml"/></Relationships>""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("xl/calcChain.xml"))
            zip.write("""<?xml version="1.0"?><calcChain/>""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write(
                (
                    """<?xml version="1.0"?><worksheet><sheetData>""" +
                        """<row r="1"><c r="A1" t="inlineStr"><is><t>POS Code</t></is></c><c r="B1" t="inlineStr"><is><t>Barcode</t></is></c><c r="C1" t="inlineStr"><is><t>PHY_QTY</t></is></c><c r="D1" t="inlineStr"><is><t>Diff Qty</t></is></c></row>""" +
                        """<row r="2" ht="15"/>""" +
                        """<row r="3"><c r="A3" t="inlineStr"><is><t>1001</t></is></c><c r="B3" t="inlineStr"><is><t>999999</t></is></c><c r="C3"><v>0</v></c></row>""" +
                        """</sheetData></worksheet>"""
                    ).toByteArray()
            )
            zip.closeEntry()
        }
        val updated = RecheckTemplateWorkbook.applyQuantities(out.toByteArray(), mapOf("1001" to 7.0))
        val entries = unzip(updated)
        assertFalse(entries.containsKey("xl/calcChain.xml"))
        val sheet = entries.getValue("xl/worksheets/sheet1.xml").toString(Charsets.UTF_8)
        assertTrue(sheet.contains("""<c r="C3"><v>7</v></c>"""))
        assertTrue(sheet.contains("""<row r="2" ht="15"/>"""))
    }

    @Test
    fun xlsxReportReader_handlesSelfClosingCellsSharedStringUnescapeAndLastRow() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("xl/sharedStrings.xml"))
            zip.write("""<?xml version="1.0"?><sst><si><t>Bread &amp; Butter</t></si></sst>""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write(
                (
                    """<?xml version="1.0"?><worksheet><sheetData>""" +
                        """<row r="1"><c r="A1" t="inlineStr"><is><t>Title</t></is></c></row>""" +
                        """<row r="2"><c r="A2" t="inlineStr"><is><t>Hdr</t></is></c></row>""" +
                        """<row r="3" ht="10"/>""" +
                        """<row r="4"><c r="D4" s="1"/><c r="E4" t="inlineStr"><is><t>2001</t></is></c><c r="F4" t="s"><v>0</v></c><c r="G4" t="inlineStr"><is><t>PCS</t></is></c><c r="H4"><v>4</v></c><c r="I4"><v>46023</v></c></row>""" +
                        """</sheetData></worksheet>"""
                    ).toByteArray()
            )
            zip.closeEntry()
        }
        val rows = XlsxReportReader.parse(out.toByteArray())
        assertEquals(1, rows.size)
        assertEquals("2001", rows[0].itemCode)
        assertEquals("Bread & Butter", rows[0].description)
        assertEquals(4.0, rows[0].quantity, 0.001)
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) out[entry.name] = zip.readBytes()
                entry = zip.nextEntry
            }
        }
        return out
    }
}
