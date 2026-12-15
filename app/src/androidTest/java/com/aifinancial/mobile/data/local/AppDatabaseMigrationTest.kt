package com.aifinancial.mobile.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An app upgrade must never cost the user a document that was captured but
 * not uploaded yet. Runs against real SQLite on a device, building each old
 * version from its committed schema in `app/schemas/`.
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrating1To2KeepsTheQueuedDocumentAndAddsTheCacheTables() {
        helper.createDatabase(TEST_DB, 1).use { db ->
            db.execSQL(
                "INSERT INTO pending_documents " +
                    "(localId, localFilePath, capturedAtEpochMillis, status, remoteDocumentId, failureReason) " +
                    "VALUES ('local-1', '/files/captures/a.jpg', 1700000000000, 'QUEUED', NULL, NULL)",
            )
        }

        // validateDroppedTables = true: also fails on any table the v2 schema
        // doesn't know about, on top of Room's own column-by-column check.
        helper.runMigrationsAndValidate(TEST_DB, 2, true, MIGRATION_1_2).use { db ->
            db.query("SELECT * FROM pending_documents").use { cursor ->
                assertThat(cursor.count).isEqualTo(1)
                cursor.moveToFirst()
                fun column(name: String) = cursor.getColumnIndexOrThrow(name)
                assertThat(cursor.getString(column("localId"))).isEqualTo("local-1")
                assertThat(cursor.getString(column("localFilePath"))).isEqualTo("/files/captures/a.jpg")
                assertThat(cursor.getLong(column("capturedAtEpochMillis"))).isEqualTo(1_700_000_000_000)
                assertThat(cursor.getString(column("status"))).isEqualTo("QUEUED")
                assertThat(cursor.isNull(column("remoteDocumentId"))).isTrue()
                assertThat(cursor.isNull(column("failureReason"))).isTrue()
            }

            for (table in listOf("cached_transactions", "cached_budgets", "cache_metadata")) {
                // Throws if the table is missing.
                db.query("SELECT * FROM $table").use { cursor ->
                    assertWithMessage(table).that(cursor.count).isEqualTo(0)
                }
            }
        }
    }

    private companion object {
        const val TEST_DB = "migration-test.db"
    }
}
