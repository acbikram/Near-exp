package com.nearexpiry.manager

import com.nearexpiry.manager.data.bluetooth.BluetoothTransferManager
import com.nearexpiry.manager.data.bluetooth.ProjectBatchTransferModel
import com.nearexpiry.manager.data.bluetooth.ProjectTransferItem
import com.nearexpiry.manager.data.bluetooth.ProjectTransferModel
import com.nearexpiry.manager.data.bluetooth.ProjectTransferProject
import com.nearexpiry.manager.data.bluetooth.validate
import com.nearexpiry.manager.domain.model.ExpiryItem
import com.nearexpiry.manager.presentation.screens.export.MultiProjectExportHelper
import com.nearexpiry.manager.utils.CompanyReportBuilder
import com.nearexpiry.manager.utils.StockReportExcel
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class MultiProjectExportTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun sampleProjectModel(id: Long, name: String) = ProjectTransferModel(
        sourceProjectId = id,
        project = ProjectTransferProject(
            name = name,
            colorHex = "#00BCD4",
            createdAt = id,
            hasCustomSort = false,
            isStockMode = false
        ),
        items = listOf(
            ProjectTransferItem(
                barcode = "628100000001$id",
                expiryDate = "2027-03-15",
                quantity = 2.0,
                createdAt = id,
                updatedAt = id,
                productName = "Item $id",
                productNameArabic = null,
                unit = "PCS",
                itemCode = "100$id",
                displayOrder = 1L
            )
        )
    )

    @Test
    fun helper_classifiesDamageStockAndNearExpiry() {
        assertEquals(
            MultiProjectExportHelper.ProjectKind.DAMAGE,
            MultiProjectExportHelper.classify(isStockFlag = true, projectName = "Damage Stock")
        )
        assertEquals(
            MultiProjectExportHelper.ProjectKind.STOCK,
            MultiProjectExportHelper.classify(isStockFlag = true, projectName = "Monthly Audit")
        )
        assertEquals(
            MultiProjectExportHelper.ProjectKind.STOCK,
            MultiProjectExportHelper.classify(isStockFlag = false, projectName = "Stock Check 2026")
        )
        assertEquals(
            MultiProjectExportHelper.ProjectKind.NEAR_EXPIRY,
            MultiProjectExportHelper.classify(isStockFlag = false, projectName = "Dairy Aisle")
        )
    }

    @Test
    fun helper_sanitizesAndDeduplicatesFileNamesCaseInsensitively() {
        assertEquals("Aisle_1_Dairy", MultiProjectExportHelper.sanitizeFileStem("  Aisle/1:Dairy  ", "Project").replace(' ', '_'))
        val used = mutableSetOf<String>()
        assertEquals("Report.xlsx", MultiProjectExportHelper.uniqueFileName("Report.xlsx", used))
        assertEquals("report_2.xlsx", MultiProjectExportHelper.uniqueFileName("report.xlsx", used))
        assertEquals("Report_3.xlsx", MultiProjectExportHelper.uniqueFileName("Report.xlsx", used))
    }

    @Test
    fun companyReportBuilder_labelsFileNameAndTitleWithProjectName() {
        val months = setOf(CompanyReportBuilder.YearMonth(2027, 1), CompanyReportBuilder.YearMonth(2027, 2))
        assertEquals(
            "Near_Expiry_Dairy_Aisle_1102_01 & 02 2027.xlsx",
            CompanyReportBuilder.fileName("1102", months, "Dairy Aisle")
        )
        assertEquals(
            "Near Expiry Form Branch 1 - Dairy Aisle (Month Of 01 & 02 2027)",
            CompanyReportBuilder.title("Branch 1", months, "Dairy Aisle")
        )
    }

    @Test
    fun bluetoothPayloadDecoder_acceptsSingleAndBatchTransfers() {
        val p1 = sampleProjectModel(1L, "Project A")
        val p2 = sampleProjectModel(2L, "Project B")

        val singleJson = json.encodeToString(ProjectTransferModel.serializer(), p1)
        val decodedSingle = BluetoothTransferManager.decodeProjectsPayload(singleJson, json)
        assertEquals(1, decodedSingle.size)
        assertEquals("Project A", decodedSingle.first().project.name)

        val batch = ProjectBatchTransferModel(projects = listOf(p1, p2))
        assertTrue(batch.validate().isSuccess)
        val batchJson = json.encodeToString(ProjectBatchTransferModel.serializer(), batch)
        val decodedBatch = BluetoothTransferManager.decodeProjectsPayload(batchJson, json)
        assertEquals(listOf("Project A", "Project B"), decodedBatch.map { it.project.name })

        assertTrue(ProjectBatchTransferModel(projects = emptyList()).validate().isFailure)
    }

    @Test
    fun buildStockRows_andStockReportExcel_fallbackWithoutTemplate() {
        val items = listOf(
            ExpiryItem(
                id = 2L,
                barcode = "6280000000002",
                expiryDate = "",
                quantity = 5.0,
                createdAt = 20L,
                updatedAt = 20L,
                productName = "Milk 1L",
                productNameArabic = "حليب 1 لتر",
                unit = "PCS",
                itemCode = "69002",
                projectId = 1L,
                displayOrder = 2L
            ),
            ExpiryItem(
                id = 1L,
                barcode = "6280000000001",
                expiryDate = "",
                quantity = Double.NaN,
                createdAt = 10L,
                updatedAt = 10L,
                productName = "",
                productNameArabic = null,
                unit = "",
                itemCode = null,
                projectId = 1L,
                displayOrder = 1L
            )
        )

        val rowsEn = MultiProjectExportHelper.buildStockRows(items, arabic = false)
        assertEquals(2, rowsEn.size)
        // Sorted by effectiveOrder (displayOrder 1 before 2)
        assertEquals("6280000000001", rowsEn[0].posCode)
        assertEquals(0.0, rowsEn[0].quantity, 0.0001)
        assertTrue(rowsEn[0].highlightPosCode)

        assertEquals("69002", rowsEn[1].posCode)
        assertEquals("Milk 1L", rowsEn[1].description)
        assertEquals("PCS", rowsEn[1].uom)
        assertEquals(5.0, rowsEn[1].quantity, 0.0001)
        assertFalse(rowsEn[1].highlightPosCode)

        val rowsAr = MultiProjectExportHelper.buildStockRows(items, arabic = true)
        assertEquals("حليب 1 لتر", rowsAr[1].description)

        val out = ByteArrayOutputStream()
        StockReportExcel.write(out, rowsEn, title = "Stock A", sheetName = "Stock A")
        var sheetXml = ""
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "xl/worksheets/sheet1.xml") {
                    sheetXml = zip.readBytes().toString(Charsets.UTF_8)
                }
                entry = zip.nextEntry
            }
        }
        assertTrue(sheetXml.contains("POS_CODE"))
        assertTrue(sheetXml.contains("69002"))
        assertTrue(sheetXml.contains("Milk 1L"))
        assertTrue(sheetXml.contains("<v>5</v>"))
    }
}
