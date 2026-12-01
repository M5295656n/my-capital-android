package ru.mycapital.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PortfolioBackupSnapshotInstrumentedTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun acceptsPreviousRoomVersionSoRoomCanRunThe20To21Migration() {
        val database = PortfolioDatabase.getInstance(context)
        database.openHelper.writableDatabase
        val snapshot = File.createTempFile("mycapital-previous-version-", ".db", context.cacheDir)
        try {
            PortfolioBackup.createConsistentSnapshot(database, snapshot)
            val previousVersionCopy = SQLiteDatabase.openDatabase(
                snapshot.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE
            )
            try {
                previousVersionCopy.execSQL("ALTER TABLE operations DROP COLUMN externalFlowAttributionAt")
                previousVersionCopy.version = PORTFOLIO_DATABASE_VERSION - 1
            } finally {
                previousVersionCopy.close()
            }

            assertEquals(PORTFOLIO_DATABASE_VERSION - 1, PortfolioBackup.validateDatabase(snapshot))
            val databaseDirectory = requireNotNull(context.getDatabasePath("my_capital.db").parentFile)
            val candidate = File.createTempFile("mycapital-restore-migration-", ".db", databaseDirectory)
            try {
                snapshot.copyTo(candidate, overwrite = true)
                assertEquals(PORTFOLIO_DATABASE_VERSION, PortfolioBackup.migrateCandidateDatabase(context, candidate))
                val migrated = SQLiteDatabase.openDatabase(
                    candidate.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY
                )
                try {
                    migrated.rawQuery(
                        "SELECT name FROM sqlite_master WHERE type='table' AND name='quote_history'",
                        null
                    ).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                    }
                    migrated.rawQuery("PRAGMA table_info(operations)", null).use { cursor ->
                        val nameColumn = cursor.getColumnIndexOrThrow("name")
                        var foundImportedAt = false
                        while (cursor.moveToNext()) {
                            if (cursor.getString(nameColumn) == "externalFlowAttributionAt") foundImportedAt = true
                        }
                        assertTrue(foundImportedAt)
                    }
                } finally {
                    migrated.close()
                }
            } finally {
                candidate.delete()
            }
        } finally {
            snapshot.delete()
        }
    }

    @Test
    fun createsConsistentSnapshotWithoutClosingLiveRoomDatabase() {
        val database = PortfolioDatabase.getInstance(context)
        database.openHelper.writableDatabase
        val snapshot = File.createTempFile("mycapital-snapshot-test-", ".db", context.cacheDir)

        try {
            val version = PortfolioBackup.createConsistentSnapshot(database, snapshot)

            assertTrue(snapshot.isFile)
            assertTrue(snapshot.length() > 0L)
            assertEquals(PORTFOLIO_DATABASE_VERSION, version)
            assertSame(database, PortfolioDatabase.getInstance(context))
            assertTrue(database.openHelper.writableDatabase.isOpen)

            val copy = SQLiteDatabase.openDatabase(
                snapshot.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
            try {
                copy.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("ok", cursor.getString(0))
                }
            } finally {
                copy.close()
            }
        } finally {
            snapshot.delete()
        }
    }
}
