package com.nearexpiry.manager.utils

import com.nearexpiry.manager.domain.model.ExpiryItem
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Turns the app's expiry items into rows for the company Near-Expiry workbook,
 * applying the company's reporting rules:
 *
 *  • Date window: items whose expiry falls from the FIRST day of next month
 *    through the LAST day of the month three months out. E.g. if today is
 *    2026-07-04 → window 2026-08-01 .. 2026-10-31 (Aug, Sep, Oct).
 *  • UOM mapping → restricted to the template's list:
 *      PCS→PCS, CTN→CTN, KGS/Kg→Kg, PKT→PKT, OFR/offer→PKT, blank/unknown→PCS.
 *  • Item description: the app's catalog name; blank if none.
 */
object CompanyReportBuilder {

    /** Excel's day 0 is 1899-12-30 (the well-known 1900 date-system base). */
    private val EXCEL_EPOCH: LocalDate = LocalDate.of(1899, 12, 30)

    private fun toExcelSerial(date: LocalDate): Long =
        ChronoUnit.DAYS.between(EXCEL_EPOCH, date)

    fun mapUom(unit: String?): String {
        val u = unit?.trim()?.uppercase() ?: return "PCS"
        return when (u) {
            "PCS", "PC" -> "PCS"
            "CTN", "CT" -> "CTN"
            "KGS", "KG" -> "Kg"
            "PKT", "OF", "OFR", "OFFER" -> "OFR"
            "" -> "PCS"
            else -> "PCS"
        }
    }

    /** A year-month the user can pick, e.g. (2026, 8). */
    data class YearMonth(val year: Int, val month: Int) : Comparable<YearMonth> {
        override fun compareTo(other: YearMonth): Int =
            if (year != other.year) year - other.year else month - other.month

        fun label(): String {
            val m = java.time.Month.of(month)
                .getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)
            return "$m $year"
        }
        /** "08 2026" style token for filenames. */
        fun token(): String = month.toString().padStart(2, '0')
    }

    /**
     * Every distinct expiry year-month present in [items], sorted chronologically
     * (soonest first). These are the options shown in the month picker.
     */
    fun availableMonths(items: List<ExpiryItem>): List<YearMonth> =
        items.mapNotNull { item ->
            ExpiryDateUtils.parseOrNull(item.expiryDate)?.let { YearMonth(it.year, it.monthValue) }
        }.distinct().sorted()

    /**
     * Builds rows for [items] whose expiry falls in one of [selectedMonths],
     * pre-filled with branch info. Sorted by **scan order** (createdAt ascending)
     * so the first-scanned item is the first row and the last-scanned is last.
     */
    fun buildRows(
        items: List<ExpiryItem>,
        selectedMonths: Set<YearMonth>,
        area: String,
        branchId: String,
        branchName: String,
        arabic: Boolean = false
    ): List<CompanyReportExcel.Row> {
        return items.mapNotNull { item ->
            val expiry = ExpiryDateUtils.parseOrNull(item.expiryDate) ?: return@mapNotNull null
            val ym = YearMonth(expiry.year, expiry.monthValue)
            if (ym !in selectedMonths) return@mapNotNull null
            // Description: Arabic name when app is Arabic (fallback to English), else English.
            val description = if (arabic) {
                item.productNameArabic?.takeIf { it.isNotBlank() }
                    ?: item.productName?.takeIf { it.isNotBlank() }
                    ?: ""
            } else {
                item.productName?.takeIf { it.isNotBlank() } ?: ""
            }
            item to CompanyReportExcel.Row(
                area = area,
                branchId = branchId,
                branchName = branchName,
                posCode = item.itemCode?.takeIf { it.isNotBlank() } ?: item.barcode,
                description = description,
                uom = mapUom(item.unit),
                qty = item.quantity,
                expiryExcelSerial = toExcelSerial(expiry)
            )
        }
            .sortedBy { it.first.effectiveOrder }   // scan order, or custom Move Up/Down arrangement if set
            .map { it.second }
    }

    private fun formatMonthRange(selectedMonths: Set<YearMonth>, separator: String, fileSafe: Boolean): String {
        val sorted = selectedMonths.sorted()
        if (sorted.isEmpty()) return LocalDate.now().year.toString()
        val distinctYears = sorted.map { it.year }.distinct()
        val tokens = if (distinctYears.size > 1) {
            val slash = if (fileSafe) "-" else "/"
            sorted.map { "${it.token()}$slash${it.year}" }
        } else {
            sorted.map { it.token() }
        }
        val pretty = when (tokens.size) {
            1 -> tokens.first()
            else -> tokens.dropLast(1).joinToString(separator) + " & " + tokens.last()
        }
        return if (distinctYears.size > 1) pretty else "$pretty ${distinctYears.first()}"
    }

    /** Filename like "Near_Expiry_1102_08,09 & 10 2026.xlsx" from selected months. */
    fun fileName(branchId: String, selectedMonths: Set<YearMonth>): String =
        "Near_Expiry_${branchId}_${formatMonthRange(selectedMonths, ",", fileSafe = true)}.xlsx"

    /** Filename tagged with [projectName] for multi-project Excel exports. */
    fun fileName(branchId: String, selectedMonths: Set<YearMonth>, projectName: String): String {
        val safe = projectName.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('_')
            .ifEmpty { "Project" }
        return "Near_Expiry_${safe}_${branchId}_${formatMonthRange(selectedMonths, ",", fileSafe = true)}.xlsx"
    }

    /** Title like "Near Expiry Form Jubail 2 (Month Of 07, 08 & 09 2026)". */
    fun title(branchName: String, selectedMonths: Set<YearMonth>): String =
        "Near Expiry Form $branchName (Month Of ${formatMonthRange(selectedMonths, ", ", fileSafe = false)})"

    /** Title tagged with [projectName] for multi-project Excel exports. */
    fun title(branchName: String, selectedMonths: Set<YearMonth>, projectName: String): String {
        val clean = projectName.trim()
        val label = if (clean.isEmpty()) branchName else "$branchName - $clean"
        return title(label, selectedMonths)
    }
}
