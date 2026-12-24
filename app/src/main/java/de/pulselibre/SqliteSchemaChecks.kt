package de.pulselibre

import android.database.sqlite.SQLiteDatabase

/** Read-only schema checks; no sqlite_master write or DDL is triggered by these queries. */
internal fun SQLiteDatabase.hasUserTable(name: String): Boolean =
    rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(name)).use { it.moveToFirst() }

internal fun SQLiteDatabase.hasUserIndex(name: String): Boolean =
    rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf(name)).use { it.moveToFirst() }

internal fun SQLiteDatabase.hasUserColumn(table: String, column: String): Boolean =
    rawQuery("PRAGMA table_info($table)", null).use { c ->
        val nameIndex = c.getColumnIndexOrThrow("name")
        var found = false
        while (c.moveToNext()) if (c.getString(nameIndex) == column) found = true
        found
    }
