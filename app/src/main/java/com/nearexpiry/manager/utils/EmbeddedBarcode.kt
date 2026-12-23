package com.nearexpiry.manager.utils

import java.util.Locale

/**
 * Parses "20"–"29"-prefixed 13-digit embedded barcodes used in-store.
 *
 * Format (13 digits): PP IIIII QQQQQ C
 *   • positions 1..2  (PP)    → prefix 20–29
 *   • positions 3..7  (IIIII) → item code (e.g. 69001, 69121)
 *   • positions 8..12 (QQQQQ) → quantity:
 *       - weight units (`KGS` / `KG`): XX.YYY (e.g. 00350 → 0.350, 01000 → 1.000)
 *       - all other units (`PCS`, `CTN`, `OFR`, `PKT`, blank, …): whole number
 *         (e.g. 00001 → 1, 00026 → 26)
 *   • position 13     (C)     → check digit (ignored)
 *
 * The item code is looked up in the catalog like a normal scan so the product
 * name and authoritative unit come from the catalog, and quantity is then
 * resolved using that catalog unit.
 */
object EmbeddedBarcode {

    data class Parsed(
        val prefix: String,
        val itemCode: String,
        val rawQtyDigits: String
    ) {
        /** Weight-based default (XX.YYY) when catalog UOM is not yet known. */
        val quantity: Double
            get() = resolveQuantity(rawQtyDigits, "KGS")
    }

    /** True if [barcode] is a 13-digit numeric code beginning with "20"–"29". */
    fun isEmbedded(barcode: String): Boolean =
        barcode.length == 13 &&
            barcode[0] == '2' &&
            barcode[1] in '0'..'9' &&
            barcode.all { it.isDigit() }

    /** True for weight-based catalog units that encode quantity as XX.YYY. */
    fun isWeightUnit(unit: String?): Boolean {
        val normalized = unit?.trim()?.uppercase(Locale.US) ?: return false
        return normalized == "KGS" || normalized == "KG"
    }

    /**
     * Resolves the 5-digit [rawQtyDigits] field using the catalog [unit]:
     * - `KGS`/`KG` → XX.YYY (2 whole + 3 decimal digits)
     * - All other units (`PCS`, `CTN`, `OFR`, `PKT`, blank/null, …) → whole number
     */
    fun resolveQuantity(rawQtyDigits: String, unit: String?): Double {
        if (rawQtyDigits.length != 5 || !rawQtyDigits.all { it.isDigit() }) return 0.0
        return if (isWeightUnit(unit)) {
            val whole = rawQtyDigits.substring(0, 2).toIntOrNull() ?: return 0.0
            val frac = rawQtyDigits.substring(2, 5).toIntOrNull() ?: return 0.0
            whole + frac / 1000.0
        } else {
            rawQtyDigits.toIntOrNull()?.toDouble() ?: 0.0
        }
    }

    /**
     * Extracts prefix, item code, and raw quantity digits from a 13-digit
     * "20"–"29" barcode, or null if it doesn't match.
     */
    fun parse(barcode: String): Parsed? {
        if (!isEmbedded(barcode)) return null
        return Parsed(
            prefix = barcode.substring(0, 2),
            itemCode = barcode.substring(2, 7),
            rawQtyDigits = barcode.substring(7, 12)
        )
    }
}
