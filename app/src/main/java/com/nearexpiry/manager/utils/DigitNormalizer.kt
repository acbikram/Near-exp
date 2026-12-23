package com.nearexpiry.manager.utils

/** Converts Arabic-Indic (٠-٩) and Eastern Arabic-Indic (۰-۹) digits to ASCII '0'-'9'. */
fun String.normalizeAsciiDigits(): String = buildString(length) {
    for (ch in this@normalizeAsciiDigits) {
        when (ch) {
            in '\u0660'..'\u0669' -> append('0' + (ch - '\u0660'))
            in '\u06F0'..'\u06F9' -> append('0' + (ch - '\u06F0'))
            else -> append(ch)
        }
    }
}
