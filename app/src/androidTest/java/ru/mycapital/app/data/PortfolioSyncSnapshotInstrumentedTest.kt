package ru.mycapital.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class PortfolioSyncSnapshotInstrumentedTest {
    private lateinit var database: PortfolioDatabase
    private lateinit var dao: PortfolioDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, PortfolioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.portfolioDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun snapshotContainsPortfolioFactsButNeverLocalIdentifiersOrFreeText() = runBlocking {
        dao.insertAsset(
            AssetEntity(
                ticker = "SBER",
                name = "Сбербанк",
                assetType = "Акция",
                quantity = 2.0,
                averagePrice = 250.0,
                currentPrice = 270.0
            )
        )
        dao.ensureCashBalance(CashBalanceEntity())
        dao.updateCashBalance(123.45)
        dao.insertOperation(
            OperationEntity(
                assetId = 999L,
                operationType = "Покупка",
                ticker = "SBER",
                quantity = 2.0,
                price = 250.0,
                commission = 1.0,
                note = "PRIVATE_NOTE_MUST_NOT_LEAVE_DEVICE",
                sourceKey = "PRIVATE_SOURCE_KEY",
                accountId = "PRIVATE_BROKER_ACCOUNT_ID"
            )
        )
        dao.insertPayout(
            PayoutEntity(
                assetId = 999L,
                ticker = "SBER",
                payoutType = "Дивиденд",
                amountPerUnit = 10.0,
                quantity = 2.0,
                totalAmount = 20.0,
                sourceKey = "PRIVATE_PAYOUT_SOURCE_KEY",
                sourceName = "PRIVATE_SOURCE_NAME"
            )
        )
        dao.insertPortfolioSnapshot(
            PortfolioSnapshotEntity(
                dateKey = "2026-12-01",
                capturedAt = 1_796_000_000_000L,
                assetsValue = 540.0,
                cashValue = 123.45,
                totalValue = 663.45,
                externalFlow = 100.0
            )
        )

        val snapshot = PortfolioSyncSnapshotBuilder.build(dao, "0.4.51", 1_796_000_001_000L)
        val json = JSONObject(snapshot.payloadJson)
        val summary = json.getJSONObject("summary")

        assertEquals(540.0, summary.getDouble("assetsValue"), 0.000001)
        assertEquals(123.45, summary.getDouble("cashValue"), 0.000001)
        assertEquals(663.45, summary.getDouble("totalValue"), 0.000001)
        assertEquals("SBER", json.getJSONArray("positions").getJSONObject(0).getString("ticker"))
        assertEquals(1, json.getJSONArray("operations").length())
        assertEquals(1, json.getJSONArray("payouts").length())
        assertEquals(1, json.getJSONArray("history").length())

        val forbidden = listOf(
            "PRIVATE_NOTE_MUST_NOT_LEAVE_DEVICE",
            "PRIVATE_SOURCE_KEY",
            "PRIVATE_BROKER_ACCOUNT_ID",
            "PRIVATE_PAYOUT_SOURCE_KEY",
            "PRIVATE_SOURCE_NAME",
            "\"assetId\"",
            "\"accountId\"",
            "\"sourceKey\"",
            "\"note\""
        )
        forbidden.forEach { assertFalse("Unexpected private field: $it", snapshot.payloadJson.contains(it)) }

        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest(snapshot.payloadJson.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedHash, snapshot.sha256)
        assertEquals(snapshot.payloadJson.toByteArray(Charsets.UTF_8).size, snapshot.payloadBytes)
        assertTrue(snapshot.payloadBytes <= 1_048_576)
        assertEquals(1, snapshot.schemaVersion)
    }
}
