package com.nearexpiry.manager.data.local.catalog

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.opencsv.CSVReaderBuilder
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Manages the product catalog SQLite database.
 *
 * The catalog is NO LONGER bundled in the APK. The app starts with an empty
 * `products` table; the user populates it by either:
 *   • Settings → Backup & Restore → "Update Product Catalog" (CSV or .db), or
 *   • Settings → Backup & Restore → "Get latest catalog from PC (WiFi)".
 *
 * Removing the bundled products.db drops the APK size dramatically.
 *
 * Schema (matches what Price_Tag_Final.py writes via export_master_to_mobile_db):
 *   TABLE products (barcode TEXT NOT NULL, pos_code TEXT, name_en TEXT,
 *                   name_ar TEXT, uom TEXT, barcode_type TEXT)
 *   INDEX idx_products_barcode ON products(barcode)
 */
@Singleton
class ProductCatalogOpenHelper @Inject constructor(
    @ApplicationContext private val context: Context
) : SQLiteOpenHelper(context, DB_NAME, null, SQLITE_VERSION) {

    companion object {
        private const val DB_NAME = "products.db"
        private const val SQLITE_VERSION = 1
        private val REQUIRED_COLUMNS = setOf(
            "barcode", "pos_code", "name_en", "name_ar", "uom", "barcode_type"
        )
    }

    private val dbFile: File by lazy { context.getDatabasePath(DB_NAME) }
    private val rwLock = ReentrantReadWriteLock()

    /** Read-only handle to the product catalog. Safe to call from a background thread. */
    fun openReadable(): SQLiteDatabase = readableDatabase

    /** Executes [block] under the catalog read lock so queries never race with DB replacement. */
    fun <T> withReadLock(block: (SQLiteDatabase) -> T): T = rwLock.read {
        block(openReadable())
    }

    override fun onCreate(db: SQLiteDatabase) {
        // Start with an empty catalog; lookups return null gracefully until
        // the user imports one.
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS products (" +
                "barcode TEXT NOT NULL, pos_code TEXT, name_en TEXT, " +
                "name_ar TEXT, uom TEXT, barcode_type TEXT)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_products_barcode ON products(barcode)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // No-op: catalog refreshes happen via importCatalog().
    }

    /** Number of products currently in the catalog (0 if empty/missing). */
    fun countProducts(): Int = try {
        withReadLock { db ->
            db.rawQuery("SELECT COUNT(*) FROM products", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    } catch (_: Exception) { 0 }

    fun isEmpty(): Boolean = countProducts() == 0

    /**
     * Replaces the catalog contents from a user-provided file. Accepts either:
     *   • a CSV exported from the master — columns matched by header name:
     *     Barcode, Pos Code, English Desc, [Arabic Desc], Prm Uom, Barcode Type, or
     *   • a prebuilt products.db SQLite file (swapped in directly).
     * Returns the number of products afterwards. Throws on an Excel/.xlsx file.
     */
    fun importCatalog(rawInput: java.io.InputStream): Int = rwLock.write {
        val input = java.io.BufferedInputStream(rawInput)
        input.mark(64)
        val prefix = ByteArray(16)
        val read = input.read(prefix).coerceAtLeast(0)
        input.reset()
        val head = String(prefix, 0, read, Charsets.ISO_8859_1)
        when {
            head.startsWith("SQLite format 3") -> replaceWithSqlite(input)
            read >= 2 && prefix[0] == 'P'.code.toByte() && prefix[1] == 'K'.code.toByte() ->
                throw IllegalArgumentException(
                    "This looks like an Excel (.xlsx) file. Please save it as CSV (UTF-8) and import that.")
            else -> replaceWithCsv(input)
        }
    }

    /** Overwrites the on-disk catalog DB with a user-supplied SQLite file. */
    private fun replaceWithSqlite(input: java.io.InputStream): Int {
        close() // release our handle before swapping the file
        val tmp = File(dbFile.parentFile, "$DB_NAME.import_tmp")
        try {
            tmp.outputStream().use { out -> input.copyTo(out) }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }

        // Validate schema, version, and readability before committing.
        val count = try {
            SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                val actualColumns = mutableSetOf<String>()
                db.rawQuery("PRAGMA table_info(products)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        if (nameIdx >= 0) actualColumns.add(c.getString(nameIdx).lowercase())
                    }
                }
                val missing = REQUIRED_COLUMNS - actualColumns
                require(missing.isEmpty()) {
                    "Catalog DB is missing columns: ${missing.joinToString()}"
                }
                if (db.version > SQLITE_VERSION) {
                    db.version = SQLITE_VERSION
                }
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_products_barcode ON products(barcode)")
                db.rawQuery("SELECT COUNT(*) FROM products", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalArgumentException("That .db file doesn't contain a valid product catalog.", e)
        }

        // Remove old DB + WAL/SHM side files, then move the new one into place.
        listOf(dbFile, File("${dbFile.path}-wal"), File("${dbFile.path}-shm")).forEach { it.delete() }
        if (!tmp.renameTo(dbFile)) {
            tmp.copyTo(dbFile, overwrite = true)
            tmp.delete()
        }
        return count
    }

    /**
     * Rebuilds the `products` table from a CSV. Existing rows are cleared and
     * replaced. Header names are matched case-insensitively and flexibly.
     */
    private fun replaceWithCsv(input: java.io.InputStream): Int {
        val csvReader = CSVReaderBuilder(input.bufferedReader(Charsets.UTF_8)).build()
        csvReader.use { reader ->
            val rawHeader = reader.readNext()
                ?: throw IllegalArgumentException("The CSV file is empty.")
            val header = rawHeader.mapIndexed { idx, value ->
                val cleaned = if (idx == 0) value.removePrefix("\uFEFF") else value
                cleaned.trim().lowercase()
            }

            val idxBarcode = csvColumnIndex(header, "barcode", "bar code")
            val idxPosCode = csvColumnIndex(header, "pos code", "poscode", "pos_code", "item code", "itemcode")
            val idxNameEn  = csvColumnIndex(header, "english desc", "english description", "name_en", "name en", "description", "desc")
            val idxNameAr  = csvColumnIndex(header, "arabic desc", "arabic description", "name_ar", "name ar")
            val idxUom     = csvColumnIndex(header, "prm uom", "uom", "unit")
            val idxType    = csvColumnIndex(header, "barcode type", "barcode_type", "type")

            if (idxBarcode < 0 || idxPosCode < 0) {
                throw IllegalArgumentException(
                    "CSV must have at least 'Barcode' and 'Pos Code' columns (header row).")
            }

            val db = writableDatabase
            var count = 0
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM products")
                db.compileStatement(
                    "INSERT INTO products (barcode, pos_code, name_en, name_ar, uom, barcode_type) VALUES (?,?,?,?,?,?)"
                ).use { stmt ->
                    while (true) {
                        val cols = reader.readNext() ?: break
                        if (cols.all { it.isBlank() }) continue
                        val barcode = cols.getOrNull(idxBarcode)?.trim().orEmpty()
                        val posCode = cols.getOrNull(idxPosCode)?.trim().orEmpty()
                        if (barcode.isEmpty() && posCode.isEmpty()) continue

                        stmt.clearBindings()
                        stmt.bindString(1, barcode)
                        bindOrNull(stmt, 2, posCode)
                        bindOrNull(stmt, 3, if (idxNameEn >= 0) cols.getOrNull(idxNameEn)?.trim() else null)
                        bindOrNull(stmt, 4, if (idxNameAr >= 0) cols.getOrNull(idxNameAr)?.trim() else null)
                        bindOrNull(stmt, 5, if (idxUom >= 0) cols.getOrNull(idxUom)?.trim() else null)
                        bindOrNull(stmt, 6, if (idxType >= 0) cols.getOrNull(idxType)?.trim() else null)
                        stmt.executeInsert()
                        count++
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return count
        }
    }

    /** Exports every catalog row, preserving duplicate barcodes for EA/POS/CTN variants. */
    fun exportEntries(): List<ProductCatalogEntry> = withReadLock { db ->
        db.query(
            "products",
            arrayOf("barcode", "pos_code", "name_en", "name_ar", "uom", "barcode_type"),
            null, null, null, null, "rowid ASC"
        ).use { cursor ->
            buildList(cursor.count) {
                while (cursor.moveToNext()) {
                    add(
                        ProductCatalogEntry(
                            barcode = cursor.getString(0),
                            posCode = if (cursor.isNull(1)) null else cursor.getString(1),
                            nameEn = if (cursor.isNull(2)) null else cursor.getString(2),
                            nameAr = if (cursor.isNull(3)) null else cursor.getString(3),
                            uom = if (cursor.isNull(4)) null else cursor.getString(4),
                            barcodeType = if (cursor.isNull(5)) null else cursor.getString(5)
                        )
                    )
                }
            }
        }
    }

    /**
     * Upserts incoming rows by barcode + barcode type + POS code. Existing local-only
     * rows are retained, while matching rows are refreshed from the sending phone.
     */
    fun mergeEntries(entries: List<ProductCatalogEntry>) = rwLock.write {
        val db = writableDatabase
        db.beginTransaction()
        try {
            entries.forEach { entry ->
                require(entry.barcode.isNotBlank() || !entry.posCode.isNullOrBlank()) {
                    "Catalog row must contain a barcode or POS code"
                }
                val existingRowId = db.query(
                    "products",
                    arrayOf("rowid"),
                    "barcode = ? AND IFNULL(barcode_type, '') = ? AND IFNULL(pos_code, '') = ?",
                    arrayOf(entry.barcode, entry.barcodeType.orEmpty(), entry.posCode.orEmpty()),
                    null, null, "rowid ASC", "1"
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

                val values = android.content.ContentValues().apply {
                    put("barcode", entry.barcode)
                    putNullable("pos_code", entry.posCode?.takeIf { it.isNotEmpty() })
                    putNullable("name_en", entry.nameEn)
                    putNullable("name_ar", entry.nameAr)
                    putNullable("uom", entry.uom)
                    putNullable("barcode_type", entry.barcodeType)
                }
                if (existingRowId != null) {
                    db.update("products", values, "rowid = ?", arrayOf(existingRowId.toString()))
                } else {
                    db.insertOrThrow("products", null, values)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun android.content.ContentValues.putNullable(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun bindOrNull(stmt: android.database.sqlite.SQLiteStatement, index: Int, value: String?) {
        if (value.isNullOrEmpty()) stmt.bindNull(index) else stmt.bindString(index, value)
    }

    private fun csvColumnIndex(header: List<String>, vararg names: String): Int {
        for (name in names) {
            val idx = header.indexOf(name.lowercase())
            if (idx >= 0) return idx
        }
        return -1
    }
}
