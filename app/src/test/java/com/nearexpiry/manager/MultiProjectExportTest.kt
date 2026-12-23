package com.nearexpiry.manager

import com.nearexpiry.manager.data.bluetooth.BluetoothTransferManager
import com.nearexpiry.manager.data.bluetooth.ProjectBatchTransferModel
import com.nearexpiry.manager.data.bluetooth.ProjectTransferItem
import com.nearexpiry.manager.data.bluetooth.ProjectTransferModel
import com.nearexpiry.manager.data.bluetooth.ProjectTransferProject
import com.nearexpiry.manager.data.bluetooth.validate
import com.nearexpiry.manager.presentation.screens.export.MultiProjectExportHelper
import com.nearexpiry.manager.utils.CompanyReportBuilder
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
