package com.nearexpiry.manager

import com.nearexpiry.manager.presentation.components.Code128Encoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Code128BarcodeTest {

    @Test
    fun patternTable_matchesIso15417Invariants() {
        assertEquals(107, Code128Encoder.PATTERNS.size)
        assertEquals(107, Code128Encoder.PATTERNS.toSet().size)
        for (i in 0..105) {
            val widths = Code128Encoder.PATTERNS[i].map { it - '0' }
            assertEquals("Symbol $i must have 6 elements", 6, widths.size)
            assertEquals("Symbol $i must sum to 11 modules", 11, widths.sum())
            assertEquals("Symbol $i bar sum must be even", 0, (widths[0] + widths[2] + widths[4]) % 2)
            assertEquals("Symbol $i space sum must be odd", 1, (widths[1] + widths[3] + widths[5]) % 2)
        }
        val stop = Code128Encoder.PATTERNS[106].map { it - '0' }
        assertEquals(7, stop.size)
        assertEquals(13, stop.sum())
    }

    @Test
    fun encodeValues_roundTripsCodeSetBAndCodeSetCWithValidChecksum() {
        val samples = listOf("69001", "690510", "6281000000015", "12345678", "ITEM-42", "A")
        for (sample in samples) {
            val codes = Code128Encoder.encodeValues(sample)
            assertTrue("Expected at least START, data, checksum, STOP for $sample", codes.size >= 4)
            assertEquals(106, codes.last())

            // Verify ISO/IEC 15417 mod-103 checksum
            val checksumIdx = codes.size - 2
            var sum = codes[0]
            for (i in 1 until checksumIdx) {
                sum += i * codes[i]
            }
            assertEquals("Checksum mismatch for $sample", sum % 103, codes[checksumIdx])

            // Decode back to exact original text
            val decoded = buildString {
                when (codes[0]) {
                    104 -> for (i in 1 until checksumIdx) append((codes[i] + 32).toChar())
                    105 -> for (i in 1 until checksumIdx) append(codes[i].toString().padStart(2, '0'))
                    else -> error("Unexpected start code: ${codes[0]}")
                }
            }
            assertEquals(sample, decoded)
        }
    }

    @Test
    fun encodeValues_usesCompactSetCForEvenDigitsAndSetBOtherwise() {
        // 6 even digits → START_C (105), 3 digit pairs, checksum, STOP (106) = 6 symbols
        val setC = Code128Encoder.encodeValues("690510")
        assertEquals(105, setC[0])
        assertEquals(6, setC.size)
        assertEquals(6 * 11 + 2 + Code128Encoder.QUIET_ZONE_MODULES * 2, Code128Encoder.totalModules(setC))

        // 5 odd digits → START_B (104), 5 chars, checksum, STOP (106) = 8 symbols
        val setB = Code128Encoder.encodeValues("69001")
        assertEquals(104, setB[0])
        assertEquals(8, setB.size)
        assertEquals(8 * 11 + 2 + Code128Encoder.QUIET_ZONE_MODULES * 2, Code128Encoder.totalModules(setB))
    }

    @Test
    fun sanitize_keepsOnlyPrintableAsciiAndEmptyEncodesEmpty() {
        assertEquals("69001-AB", Code128Encoder.sanitize("69001\n-AB\u0007"))
        assertEquals(0, Code128Encoder.encodeValues("").size)
        assertEquals(0, Code128Encoder.totalModules(IntArray(0)))
    }
}
