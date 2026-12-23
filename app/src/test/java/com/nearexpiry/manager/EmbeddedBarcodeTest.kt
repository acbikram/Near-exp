package com.nearexpiry.manager

import com.nearexpiry.manager.utils.EmbeddedBarcode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedBarcodeTest {

    @Test
    fun isEmbedded_acceptsAllPrefixes20Through29With13DigitsOnly() {
        for (prefix in 20..29) {
            val code = "${prefix}69001000017"
            assertTrue("Expected prefix $prefix to be recognized", EmbeddedBarcode.isEmbedded(code))
        }
        assertFalse(EmbeddedBarcode.isEmbedded("1969001000017"))
        assertFalse(EmbeddedBarcode.isEmbedded("3069001000017"))
        assertFalse(EmbeddedBarcode.isEmbedded("256900100001"))   // 12 digits
        assertFalse(EmbeddedBarcode.isEmbedded("25690010000178")) // 14 digits
        assertFalse(EmbeddedBarcode.isEmbedded("256900100001A"))  // non-digit
    }

    @Test
    fun parse_userExamplesForPcsResolveAsWholeNumbers() {
        val first = EmbeddedBarcode.parse("2569001000017")
        assertNotNull(first)
        assertEquals("25", first!!.prefix)
        assertEquals("69001", first.itemCode)
        assertEquals(1.0, EmbeddedBarcode.resolveQuantity(first.rawQtyDigits, "PCS"), 0.0001)

        val second = EmbeddedBarcode.parse("2369121000269")
        assertNotNull(second)
        assertEquals("23", second!!.prefix)
        assertEquals("69121", second.itemCode)
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity(second.rawQtyDigits, "PCS"), 0.0001)
    }

    @Test
    fun resolveQuantity_usesDecimalForWeightUnitsAndWholeNumberForOthers() {
        // Weight units (case/whitespace insensitive)
        assertEquals(0.35, EmbeddedBarcode.resolveQuantity("00350", "KGS"), 0.0001)
        assertEquals(1.0, EmbeddedBarcode.resolveQuantity("01000", "KG"), 0.0001)
        assertEquals(12.5, EmbeddedBarcode.resolveQuantity("12500", " kg "), 0.0001)

        // Non-weight units and blank/null use whole numbers
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity("00026", "PC"), 0.0001)
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity("00026", "CTN"), 0.0001)
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity("00026", "OFR"), 0.0001)
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity("00026", "PKT"), 0.0001)
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity("00026", ""), 0.0001)
        assertEquals(26.0, EmbeddedBarcode.resolveQuantity("00026", null), 0.0001)
    }

    @Test
    fun parse_zeroQuantityReturnsNullWhenFilteredForManualFallback() {
        val parsed = EmbeddedBarcode.parse("2069001000001")
        assertNotNull(parsed)
        assertEquals(0.0, EmbeddedBarcode.resolveQuantity(parsed!!.rawQtyDigits, "PCS"), 0.0001)
        assertEquals(0.0, EmbeddedBarcode.resolveQuantity(parsed.rawQtyDigits, "KGS"), 0.0001)
        assertNull(EmbeddedBarcode.parse("226905100350")) // 12 digits rejected
    }
}
