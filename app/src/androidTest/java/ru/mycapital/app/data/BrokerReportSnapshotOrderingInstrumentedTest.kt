package ru.mycapital.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrokerReportSnapshotOrderingInstrumentedTest {
    private lateinit var database: PortfolioDatabase
    private lateinit var repository: PortfolioRepository
    private lateinit var dao: PortfolioDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, PortfolioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.portfolioDao()
        repository = PortfolioRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun olderReportImportsMissingHistoryButCannotOverwriteNewerCashOrPositions() = runBlocking {
        val novemberSnapshotAt = LocalDate.parse("2026-11-01")
            .atStartOfDay()
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
        dao.insertPortfolioSnapshot(
            PortfolioSnapshotEntity(
                dateKey = "2026-11-01",
                capturedAt = novemberSnapshotAt,
                assetsValue = 0.0,
                cashValue = 100.0,
                totalValue = 100.0
            )
        )
        val newer = report(
            periodStart = LocalDate.parse("2026-11-01"),
            periodEnd = LocalDate.parse("2026-11-30"),
            closingCash = 200.0,
            quantity = 5.0
        )
        val newerResult = repository.importAndReconcileBrokerReport(newer)
        assertTrue(newerResult.reconciliation.snapshotApplied)
        val newerSnapshotImportedAt = dao.getBrokerCashOpenings("403RY0J").single().importedAt
        assertTrue(newerSnapshotImportedAt > novemberSnapshotAt)
        assertEquals(200.0, dao.getCashBalance()!!, 0.000001)
        assertEquals(5.0, dao.getAssetByTicker("ABC")!!.quantity, 0.000001)

        val older = report(
            periodStart = LocalDate.parse("2026-10-01"),
            periodEnd = LocalDate.parse("2026-10-31"),
            closingCash = 50.0,
            quantity = 2.0,
            cashFlows = listOf(
                BrokerReportCashFlow(
                    date = LocalDate.parse("2026-10-15"),
                    description = "Зачисление д/с",
                    credit = 50.0,
                    debit = 0.0,
                    rowKey = "SBER:CASH:2026-10-15:deposit:50"
                )
            )
        )
        val olderResult = repository.importAndReconcileBrokerReport(older)

        assertFalse(olderResult.reconciliation.snapshotApplied)
        assertEquals(200.0, olderResult.reconciliation.resultingCash, 0.000001)
        assertEquals(200.0, dao.getCashBalance()!!, 0.000001)
        assertEquals(5.0, dao.getAssetByTicker("ABC")!!.quantity, 0.000001)
        // Historical ledger rows are still imported from the older report.
        assertEquals(1, olderResult.history.imported)
        assertEquals(1, dao.observeOperations().first().size)
        // The stale report did not change live balances. Its missing cash flow
        // belongs to the timestamp of the newer accepted broker snapshot.
        val importedOldDeposit = dao.observeOperations().first().single()
        assertEquals(newerSnapshotImportedAt, importedOldDeposit.externalFlowAttributionAt)
        val flowsSinceNovemberSnapshot = dao.getExternalFlowsSince(novemberSnapshotAt)
        assertEquals(1, flowsSinceNovemberSnapshot.size)
        assertEquals(50.0, calculateExternalFlow(flowsSinceNovemberSnapshot), 0.000001)
        // The latest known report period remains the November statement.
        assertEquals(
            listOf("2026-11-30"),
            dao.getBrokerCashOpenings("403RY0J").map { it.periodEnd }
        )
    }

    @Test
    fun lateImportedHistoricalDepositIsCountedOnImportTimelineAndOnlyOnce() = runBlocking {
        val previousSnapshotAt = LocalDate.parse("2026-11-01")
            .atStartOfDay()
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
        dao.insertPortfolioSnapshot(
            PortfolioSnapshotEntity(
                dateKey = "2026-11-01",
                capturedAt = previousSnapshotAt,
                assetsValue = 0.0,
                cashValue = 100.0,
                totalValue = 100.0
            )
        )

        val historicalReport = report(
            periodStart = LocalDate.parse("2026-10-01"),
            periodEnd = LocalDate.parse("2026-10-31"),
            closingCash = 150.0,
            quantity = 5.0,
            cashFlows = listOf(
                BrokerReportCashFlow(
                    date = LocalDate.parse("2026-10-15"),
                    description = "Зачисление д/с",
                    credit = 50.0,
                    debit = 0.0,
                    rowKey = "SBER:CASH:2026-10-15:deposit:50"
                )
            )
        )

        val firstImport = repository.importAndReconcileBrokerReport(historicalReport)
        assertTrue(firstImport.reconciliation.snapshotApplied)
        assertTrue(firstImport.reconciliation.externalFlowAttributionTimestamp != null)
        assertEquals(1, firstImport.history.imported)

        val firstFlows = dao.getExternalFlowsSince(previousSnapshotAt)
        assertEquals(1, firstFlows.size)
        assertTrue(firstFlows.single().operationDate < previousSnapshotAt)
        assertTrue((firstFlows.single().externalFlowAttributionAt ?: 0L) > previousSnapshotAt)
        assertEquals(50.0, calculateExternalFlow(firstFlows), 0.000001)

        // Existing manual operations still use operationDate when no attribution timestamp exists.
        dao.insertOperation(
            OperationEntity(
                assetId = null,
                operationType = "Пополнение",
                ticker = "RUB",
                quantity = 1.0,
                price = 10.0,
                operationDate = previousSnapshotAt + 1_000L
            )
        )
        val mixedFlows = dao.getExternalFlowsSince(previousSnapshotAt)
        assertEquals(2, mixedFlows.size)
        assertEquals(60.0, calculateExternalFlow(mixedFlows), 0.000001)

        val repeatedImport = repository.importAndReconcileBrokerReport(historicalReport)
        assertEquals(0, repeatedImport.history.imported)
        assertEquals(1, repeatedImport.history.duplicates)
        val flowsAfterReimport = dao.getExternalFlowsSince(previousSnapshotAt)
        assertEquals(2, flowsAfterReimport.size)
        assertEquals(60.0, calculateExternalFlow(flowsAfterReimport), 0.000001)
    }

    @Test
    fun lateHistoricalFlowBackfillsDailySnapshotAlreadyCapturedFromNewerReport() = runBlocking {
        val newer = report(
            periodStart = LocalDate.parse("2026-11-01"),
            periodEnd = LocalDate.parse("2026-11-30"),
            closingCash = 200.0,
            quantity = 5.0
        )
        repository.importAndReconcileBrokerReport(newer)
        val newerSnapshotImportedAt = dao.getBrokerCashOpenings("403RY0J").single().importedAt
        val alreadyCapturedAt = newerSnapshotImportedAt
        dao.insertPortfolioSnapshot(
            PortfolioSnapshotEntity(
                dateKey = "2026-12-01",
                capturedAt = alreadyCapturedAt,
                assetsValue = 60.0,
                cashValue = 200.0,
                totalValue = 260.0
            )
        )

        val older = report(
            periodStart = LocalDate.parse("2026-10-01"),
            periodEnd = LocalDate.parse("2026-10-31"),
            closingCash = 50.0,
            quantity = 2.0,
            cashFlows = listOf(
                BrokerReportCashFlow(
                    date = LocalDate.parse("2026-10-15"),
                    description = "Зачисление д/с",
                    credit = 50.0,
                    debit = 0.0,
                    rowKey = "SBER:CASH:2026-10-15:deposit:50"
                )
            )
        )
        val result = repository.importAndReconcileBrokerReport(older)

        assertFalse(result.reconciliation.snapshotApplied)
        val importedDeposit = dao.observeOperations().first().single()
        assertEquals(newerSnapshotImportedAt, importedDeposit.externalFlowAttributionAt)
        val latestSnapshot = dao.getLatestPortfolioSnapshot()!!
        assertEquals("2026-12-01", latestSnapshot.dateKey)
        assertEquals(50.0, latestSnapshot.externalFlow, 0.000001)
        assertTrue(dao.getExternalFlowsSince(alreadyCapturedAt).isEmpty())
    }

    @Test
    fun correctedReportForSamePeriodCanRefreshSnapshot() = runBlocking {
        val first = report(
            periodStart = LocalDate.parse("2026-11-01"),
            periodEnd = LocalDate.parse("2026-11-30"),
            closingCash = 200.0,
            quantity = 5.0
        )
        repository.importAndReconcileBrokerReport(first)

        val corrected = first.copy(
            closingCash = 210.0,
            assets = first.assets.map { it.copy(closingQuantity = 6.0, closingValue = 72.0) },
            cashFlows = listOf(
                BrokerReportCashFlow(
                    date = LocalDate.parse("2026-11-15"),
                    description = "Зачисление д/с",
                    credit = 50.0,
                    debit = 0.0,
                    rowKey = "SBER:CASH:2026-11-15:deposit:50"
                )
            )
        )
        val result = repository.importAndReconcileBrokerReport(corrected)

        assertTrue(result.reconciliation.snapshotApplied)
        assertEquals(null, result.reconciliation.externalFlowAttributionTimestamp)
        assertEquals(210.0, dao.getCashBalance()!!, 0.000001)
        assertEquals(6.0, dao.getAssetByTicker("ABC")!!.quantity, 0.000001)
        val samePeriodDeposit = dao.observeOperations().first().single()
        assertEquals(null, samePeriodDeposit.externalFlowAttributionAt)
        val decemberSnapshotAt = LocalDate.parse("2026-12-01")
            .atStartOfDay()
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
        assertTrue(dao.getExternalFlowsSince(decemberSnapshotAt).isEmpty())
    }

    private fun report(
        periodStart: LocalDate,
        periodEnd: LocalDate,
        closingCash: Double,
        quantity: Double,
        cashFlows: List<BrokerReportCashFlow> = emptyList()
    ) = SberBrokerReport(
        accountId = "403RY0J",
        periodStart = periodStart,
        periodEnd = periodEnd,
        openingCash = 100.0,
        cashCredits = cashFlows.sumOf { it.credit },
        cashDebits = cashFlows.sumOf { it.debit },
        closingCash = closingCash,
        assets = listOf(
            BrokerReportAsset(
                name = "ABC",
                ticker = "ABC",
                isin = "RU000A",
                openingQuantity = quantity,
                closingQuantity = quantity,
                closingPrice = 12.0,
                closingValue = quantity * 12.0,
                assetType = "Акция"
            )
        ),
        cashFlows = cashFlows,
        trades = emptyList()
    )
}
