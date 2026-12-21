package ru.mycapital.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrokerReportRepositoryInstrumentedTest {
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
    fun historyImportIsIdempotentAndDoesNotChangeCashOrPositions() = runBlocking {
        val assetId = dao.insertAsset(
            AssetEntity(ticker = "ABC", name = "ABC", assetType = "Акция",
                quantity = 3.0, averagePrice = 10.0, currentPrice = 11.0)
        )
        dao.ensureCashBalance(CashBalanceEntity(balance = 100.0))
        val report = report(
            accountId = "403RY0J",
            cashFlows = listOf(
                BrokerReportCashFlow(LocalDate.parse("2026-10-30"), "Зачисление д/с", 50.0, 0.0, "CASH:1")
            ),
            trades = listOf(
                trade("101", "И"),
                trade("102", "ЗО")
            )
        )

        val first = repository.importBrokerReportHistory(report)
        val second = repository.importBrokerReportHistory(report)

        assertEquals(3, first.imported)
        assertEquals(0, first.duplicates)
        assertEquals(0, first.unsettledSkipped)
        assertEquals(0, second.imported)
        assertEquals(3, second.duplicates)
        assertEquals(0, second.unsettledSkipped)
        assertEquals(100.0, dao.getCashBalance()!!, 0.000001)
        assertEquals(3.0, dao.getAsset(assetId)!!.quantity, 0.000001)
        assertEquals(3, dao.observeOperations().first().size)
        assertNotNull(dao.getOperationBySourceKey("SBER:403RY0J:CASH:1"))
        assertNotNull(dao.getOperationBySourceKey("SBER:403RY0J:TRADE:101"))
        assertNotNull(dao.getOperationBySourceKey("SBER:403RY0J:TRADE:102"))
    }


    @Test
    fun unsettledBuyUsesPlannedSnapshotAndIsNotCountedAgainAfterSettlement() = runBlocking {
        val pendingTrade = trade("18024861254", "ЗО").copy(
            tradeDate = LocalDate.parse("2026-11-03"),
            settlementDate = LocalDate.parse("2026-11-05"),
            name = "Сбербанк России",
            ticker = "SBER",
            quantity = 1.0,
            price = 291.23,
            grossAmount = 291.23,
            brokerFee = 0.17,
            exchangeFee = 0.09
        )
        val pendingReport = report(
            accountId = "403RY0J",
            closingCash = 561.91,
            plannedClosingCash = 270.42,
            assets = listOf(
                BrokerReportAsset(
                    name = "Сбербанк России",
                    ticker = "SBER",
                    isin = "RU0009029540",
                    openingQuantity = 7.0,
                    closingQuantity = 7.0,
                    closingPrice = 292.17,
                    closingValue = 2045.19,
                    assetType = "Акция",
                    plannedClosingQuantity = 8.0
                )
            ),
            trades = listOf(pendingTrade)
        )

        val first = repository.importAndReconcileBrokerReport(pendingReport)
        assertEquals(1, first.history.imported)
        assertEquals(0, first.history.unsettledSkipped)
        assertEquals(8.0, dao.getAssetByTicker("SBER")!!.quantity, 0.000001)
        assertEquals(270.42, dao.getCashBalance()!!, 0.000001)
        val importedTrade = dao.getOperationBySourceKey("SBER:403RY0J:TRADE:18024861254")
        assertNotNull(importedTrade)
        assertEquals(291.49, importedTrade!!.quantity * importedTrade.price + importedTrade.commission, 0.001)

        // A later statement shows the same purchase as settled and the planned
        // balances now equal the settled balances. Re-import must not add it twice.
        val settledReport = pendingReport.copy(
            closingCash = 270.42,
            plannedClosingCash = 270.42,
            assets = pendingReport.assets.map {
                it.copy(closingQuantity = 8.0, plannedClosingQuantity = 8.0)
            },
            trades = listOf(pendingTrade.copy(status = "И"))
        )
        val second = repository.importAndReconcileBrokerReport(settledReport)
        assertEquals(0, second.history.imported)
        assertEquals(1, second.history.duplicates)
        assertEquals(8.0, dao.getAssetByTicker("SBER")!!.quantity, 0.000001)
        assertEquals(270.42, dao.getCashBalance()!!, 0.000001)
        assertEquals(1, dao.observeOperations().first().count { it.sourceKey == "SBER:403RY0J:TRADE:18024861254" })
    }

    @Test
    fun payoutImportsUseCreditedNetAmountsAndRecordScopedInternalTransfers() = runBlocking {
        dao.ensureCashBalance(CashBalanceEntity(balance = 250.0))
        val report = report(
            cashFlows = listOf(
                BrokerReportCashFlow(LocalDate.parse("2026-10-20"),
                    "Выплата дивидендов Т-Технологии. Налог удержан.", 8.40, 0.0, "DIV:1", "T"),
                BrokerReportCashFlow(LocalDate.parse("2026-10-14"),
                    "Выплата купонов ОФЗ 26228, номер купона 15", 38.15, 0.0, "COUPON:1", "SU26228RMFS9"),
                BrokerReportCashFlow(LocalDate.parse("2026-10-14"),
                    "Перевод д/с с договора 403RY0J на договор S25F9ZU", 0.0, 800.0, "TRANSFER:1")
            )
        )

        val first = repository.importBrokerReportHistory(report)
        val second = repository.importBrokerReportHistory(report)
        val operations = dao.observeOperations().first()
        val payouts = dao.observePayouts().first()

        assertEquals(3, first.imported) // dividend, coupon and one account-side internal transfer
        assertEquals(2, first.payoutsImported)
        assertEquals(0, first.duplicates)
        assertEquals(0, second.imported)
        assertEquals(0, second.payoutsImported)
        assertEquals(3, second.duplicates)
        assertEquals(250.0, dao.getCashBalance()!!, 0.000001)
        assertEquals(2, payouts.size)
        val importedDividend = payouts.single { it.payoutType == "Дивиденд" }
        val importedCoupon = payouts.single { it.payoutType == "Купон" }
        assertEquals("RECEIVED", importedDividend.status)
        assertEquals(8.40, importedDividend.reportedNetAmount!!, 0.000001)
        assertEquals(0.0, importedDividend.totalAmount, 0.000001)
        assertEquals(0.0, importedDividend.taxAmount, 0.000001)
        assertNotNull(importedDividend.actualDate)
        assertEquals(38.15, importedCoupon.reportedNetAmount!!, 0.000001)
        assertEquals("SU26228RMFS9", importedCoupon.ticker)
        assertEquals(3, operations.size)
        assertEquals(setOf("Дивиденд", "Купон", "Внутренний перевод исходящий"), operations.map { it.operationType }.toSet())
        assertEquals(8.40, operations.single { it.operationType == "Дивиденд" }.price, 0.000001)
        assertEquals(38.15, operations.single { it.operationType == "Купон" }.price, 0.000001)
        assertEquals("T", operations.single { it.operationType == "Дивиденд" }.ticker)
        assertEquals("SU26228RMFS9", operations.single { it.operationType == "Купон" }.ticker)
        assertEquals(null, dao.getOperationBySourceKey("TRANSFER:1"))
        val internalTransfer = dao.getOperationBySourceKey("SBER:403RY0J:CASH:TRANSFER:1")
        assertNotNull(internalTransfer)
        assertEquals("403RY0J", internalTransfer!!.accountId)
    }


    @Test
    fun identicalOperationsFromDifferentBrokerageAccountsAreImportedSeparately() = runBlocking {
        val sameCashFlow = BrokerReportCashFlow(
            LocalDate.parse("2026-10-30"), "Зачисление д/с", 50.0, 0.0, "CASH:SAME"
        )
        val mainAccount = report(accountId = "403RY0J", cashFlows = listOf(sameCashFlow))
        val iisAccount = report(accountId = "S25F9ZU", cashFlows = listOf(sameCashFlow))

        val mainResult = repository.importBrokerReportHistory(mainAccount)
        val iisResult = repository.importBrokerReportHistory(iisAccount)
        val repeatedIisResult = repository.importBrokerReportHistory(iisAccount)

        assertEquals(1, mainResult.imported)
        assertEquals(1, iisResult.imported)
        assertEquals(1, repeatedIisResult.duplicates)
        assertEquals(2, dao.observeOperations().first().size)
        assertNotNull(dao.getOperationBySourceKey("SBER:403RY0J:CASH:SAME"))
        assertNotNull(dao.getOperationBySourceKey("SBER:S25F9ZU:CASH:SAME"))
    }

    @Test
    fun legacyPayoutKeysPreventDuplicateWhenOldReportIsReimported() = runBlocking {
        dao.insertPayout(
            PayoutEntity(
                assetId = null, ticker = "T", payoutType = "Дивиденд",
                amountPerUnit = 0.0, quantity = 0.0, totalAmount = 0.0,
                expectedDate = null, actualDate = 1_792_468_800_000L,
                status = "RECEIVED", sourceKey = "SBER:PAYOUT:DIV:LEGACY",
                reportedNetAmount = 8.40
            )
        )
        dao.insertPayout(
            PayoutEntity(
                assetId = null, ticker = "YDEX", payoutType = "Дивиденд",
                amountPerUnit = 0.0, quantity = 0.0, totalAmount = 0.0,
                expectedDate = null, actualDate = 1_792_468_800_000L,
                status = "RECEIVED", sourceKey = "DIV:LEGACY-ROW",
                reportedNetAmount = 12.50
            )
        )
        val result = repository.importBrokerReportHistory(
            report(cashFlows = listOf(
                BrokerReportCashFlow(
                    LocalDate.parse("2026-10-20"),
                    "Выплата дивидендов Т-Технологии. Налог удержан.",
                    8.40, 0.0, "DIV:LEGACY", "T"
                ),
                BrokerReportCashFlow(
                    LocalDate.parse("2026-10-21"),
                    "Выплата дивидендов Яндекс. Налог удержан.",
                    12.50, 0.0, "DIV:LEGACY-ROW", "YDEX"
                )
            ))
        )

        assertEquals(0, result.payoutsImported)
        assertEquals(2, dao.observePayouts().first().size)
        assertNotNull(dao.getPayoutBySourceKey("SBER:PAYOUT:DIV:LEGACY"))
        assertNotNull(dao.getPayoutBySourceKey("DIV:LEGACY-ROW"))
    }

    @Test
    fun identicalPayoutRowsFromDifferentBrokerageAccountsRemainSeparate() = runBlocking {
        val samePayout = BrokerReportCashFlow(
            LocalDate.parse("2026-10-20"),
            "Выплата дивидендов Т-Технологии. Налог удержан.",
            8.40, 0.0, "DIV:SAME", "T"
        )
        val mainAccount = report(accountId = "403RY0J", cashFlows = listOf(samePayout))
        val iisAccount = report(accountId = "S25F9ZU", cashFlows = listOf(samePayout))

        val mainResult = repository.importBrokerReportHistory(mainAccount)
        val iisResult = repository.importBrokerReportHistory(iisAccount)
        val repeatedIisResult = repository.importBrokerReportHistory(iisAccount)

        assertEquals(1, mainResult.payoutsImported)
        assertEquals(1, iisResult.payoutsImported)
        assertEquals(0, repeatedIisResult.payoutsImported)
        assertEquals(1, repeatedIisResult.duplicates)
        assertNotNull(dao.getPayoutBySourceKey("SBER:403RY0J:PAYOUT:DIV:SAME"))
        assertNotNull(dao.getPayoutBySourceKey("SBER:S25F9ZU:PAYOUT:DIV:SAME"))
        assertEquals(2, dao.observePayouts().first().size)
    }

    @Test
    fun legacyUnscopedKeysFromAnotherAccountDoNotSuppressImportButUnknownKeysRemainAmbiguous() = runBlocking {
        dao.insertOperation(
            OperationEntity(
                assetId = null, operationType = "Пополнение", ticker = "RUB",
                quantity = 1.0, price = 50.0, sourceKey = "CASH:SAME",
                accountId = "403RY0J"
            )
        )
        dao.insertOperation(
            OperationEntity(
                assetId = null, operationType = "Покупка", ticker = "ABC",
                quantity = 1.0, price = 10.0, sourceKey = "SBER:42",
                accountId = "403RY0J"
            )
        )
        dao.insertOperation(
            OperationEntity(
                assetId = null, operationType = "Пополнение", ticker = "RUB",
                quantity = 1.0, price = 75.0, sourceKey = "CASH:AMBIG",
                accountId = null
            )
        )

        val report = report(
            accountId = "S25F9ZU",
            cashFlows = listOf(
                BrokerReportCashFlow(
                    LocalDate.parse("2026-10-30"), "Зачисление д/с",
                    50.0, 0.0, "CASH:SAME"
                ),
                BrokerReportCashFlow(
                    LocalDate.parse("2026-10-30"), "Зачисление д/с",
                    75.0, 0.0, "CASH:AMBIG"
                )
            ),
            trades = listOf(trade("42", "И"))
        )

        val first = repository.importBrokerReportHistory(report)
        val repeated = repository.importBrokerReportHistory(report)

        assertEquals(2, first.imported)
        assertEquals(1, first.duplicates) // the account-less legacy row remains ambiguous
        assertEquals(0, first.unsettledSkipped)
        assertEquals(0, repeated.imported)
        assertEquals(3, repeated.duplicates)
        assertEquals(2, dao.getOperationsForAccount("403RY0J").size)
        assertEquals(2, dao.getOperationsForAccount("S25F9ZU").size)
        assertNotNull(dao.getOperationBySourceKey("SBER:S25F9ZU:CASH:SAME"))
        assertNotNull(dao.getOperationBySourceKey("SBER:S25F9ZU:TRADE:42"))
        assertEquals(1, dao.observeOperations().first().count { it.sourceKey == "CASH:AMBIG" })
    }

    @Test
    fun legacyUnscopedImportKeyPreventsReimportAfterUpgrade() = runBlocking {
        dao.insertOperation(
            OperationEntity(
                assetId = null, operationType = "Пополнение", ticker = "RUB",
                quantity = 1.0, price = 50.0, sourceKey = "LEGACY:CASH:1"
            )
        )
        val result = repository.importBrokerReportHistory(
            report(cashFlows = listOf(
                BrokerReportCashFlow(LocalDate.parse("2026-10-30"),
                    "Зачисление д/с", 50.0, 0.0, "LEGACY:CASH:1")
            ))
        )

        assertEquals(0, result.imported)
        assertEquals(1, result.duplicates)
        assertEquals(1, dao.observeOperations().first().size)
    }

    @Test
    fun snapshotReconciliationSetsAbsoluteCashAndCreatesPreviouslyUnknownHeldAssets() = runBlocking {
        val assetId = dao.insertAsset(
            AssetEntity(ticker = "ABC", name = "ABC", assetType = "Акция",
                quantity = 2.0, averagePrice = 10.0, currentPrice = 11.0)
        )
        dao.ensureCashBalance(CashBalanceEntity(balance = 5.0))
        val report = report(
            closingCash = 42.0,
            assets = listOf(
                BrokerReportAsset("ABC", "ABC", "RU000A", 2.0, 4.0, 12.0, 48.0),
                BrokerReportAsset("Unknown", "XYZ", "RU000B", 0.0, 1.0, 5.0, 5.0),
                // Sber can list fully sold securities with zero closing quantity.
                BrokerReportAsset("Closed unknown", "OLD", "RU000C", 1.0, 0.0, 47.19, 0.0)
            )
        )

        val result = repository.reconcileBrokerReportSnapshot(report)
        val updated = dao.getAsset(assetId)!!

        assertEquals(2, result.matchedAssets) // ABC already existed; XYZ was created from the broker snapshot
        assertEquals(0, result.unmatchedReportAssets)
        assertEquals(5.0, result.previousCash, 0.000001)
        assertEquals(42.0, dao.getCashBalance()!!, 0.000001)
        assertEquals(4.0, updated.quantity, 0.000001)
        assertEquals(12.0, updated.currentPrice, 0.000001)
        assertEquals(10.0, updated.averagePrice, 0.000001)
        val created = dao.getAssetByTicker("XYZ")
        assertNotNull(created)
        assertEquals(1.0, created!!.quantity, 0.000001)
        assertEquals(5.0, created.currentPrice, 0.000001)
        assertEquals(0.0, created.averagePrice, 0.000001)
        assertEquals(null, dao.getAssetByTicker("OLD"))
    }

    @Test
    fun snapshotCreatesCompanySharesAsStocksUsingBrokerSecurityDirectoryType() = runBlocking {
        val report = report(
            accountId = "S25F9ZU",
            assets = listOf(
                BrokerReportAsset(
                    name = "Сбербанк",
                    ticker = "SBER",
                    isin = "RU0009029540",
                    openingQuantity = 0.0,
                    closingQuantity = 2.0,
                    closingPrice = 300.0,
                    closingValue = 600.0,
                    assetType = "Акция"
                )
            )
        )

        repository.reconcileBrokerReportSnapshot(report)

        val imported = dao.getAssetByTicker("SBER")
        assertNotNull(imported)
        assertEquals("Акция", imported!!.assetType)
        assertEquals(2.0, imported.quantity, 0.000001)
    }

    @Test
    fun snapshotReconciliationAggregatesCashAndPositionsAcrossBrokerAccounts() = runBlocking {
        val assetId = dao.insertAsset(
            AssetEntity(ticker = "ABC", name = "ABC", assetType = "Акция",
                quantity = 99.0, averagePrice = 10.0, currentPrice = 11.0)
        )

        val mainResult = repository.reconcileBrokerReportSnapshot(
            report(
                accountId = "403RY0J",
                closingCash = 42.0,
                assets = listOf(BrokerReportAsset("ABC", "ABC", "RU000A", 0.0, 4.0, 12.0, 48.0))
            )
        )
        assertEquals(42.0, mainResult.resultingCash, 0.000001)
        assertEquals(4.0, dao.getAsset(assetId)!!.quantity, 0.000001)

        val iisResult = repository.reconcileBrokerReportSnapshot(
            report(
                accountId = "S25F9ZU",
                closingCash = 9.63,
                assets = listOf(BrokerReportAsset("ABC", "ABC", "RU000A", 0.0, 3.0, 12.0, 36.0))
            )
        )
        assertEquals(51.63, iisResult.resultingCash, 0.000001)
        assertEquals(51.63, dao.getCashBalance()!!, 0.000001)
        assertEquals(7.0, dao.getAsset(assetId)!!.quantity, 0.000001)

        val updatedMain = repository.reconcileBrokerReportSnapshot(
            report(
                accountId = "403RY0J",
                closingCash = 50.0,
                assets = listOf(BrokerReportAsset("ABC", "ABC", "RU000A", 0.0, 5.0, 13.0, 65.0))
            )
        )
        assertEquals(59.63, updatedMain.resultingCash, 0.000001)
        assertEquals(59.63, dao.getCashBalance()!!, 0.000001)
        assertEquals(8.0, dao.getAsset(assetId)!!.quantity, 0.000001)
        assertEquals(13.0, dao.getAsset(assetId)!!.currentPrice, 0.000001)
    }

    @Test
    fun reimportRemovesOnlyIisRegisterRowsAlreadyPresentInGeneralCashTable() = runBlocking {
        val date = LocalDate.parse("2026-10-12")
        val depositDate = date.atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        val transferLocalDate = LocalDate.parse("2026-10-14")
        val transferDate = transferLocalDate.atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        dao.insertOperation(
            OperationEntity(
                assetId = null, operationType = "Пополнение", ticker = "RUB",
                quantity = 1.0, price = 1_800.0, operationDate = depositDate,
                note = "Импорт из брокерского отчёта: Зачисление д/с на ИИС",
                sourceKey = "SBER:S25F9ZU:CASH:SBER:IIS:CASH:2026-10-12:1800.0:0.0:0",
                accountId = "S25F9ZU"
            )
        )
        dao.insertOperation(
            OperationEntity(
                assetId = null, operationType = "Внутренний перевод входящий", ticker = "RUB",
                quantity = 1.0, price = 800.0, operationDate = transferDate,
                note = "Импорт из брокерского отчёта: Перевод д/с с договора 403RY0J на договор S25F9ZU",
                sourceKey = "SBER:S25F9ZU:CASH:SBER:IIS:CASH:2026-10-14:800.0:0.0:0",
                accountId = "S25F9ZU"
            )
        )

        val report = report(
            accountId = "S25F9ZU",
            cashFlows = listOf(
                BrokerReportCashFlow(
                    date, "Зачисление д/с", 1_800.0, 0.0,
                    "SBER:CASH:2026-10-12:Зачисление д/с:1800.0:0.0:0"
                ),
                BrokerReportCashFlow(
                    transferLocalDate, "Перевод д/с с договора 403RY0J, ТП Основной рынок на договор S25F9ZU, ТП Основной рынок",
                    800.0, 0.0,
                    "SBER:CASH:2026-10-14:transfer:800.0:0.0:0"
                )
            )
        )

        val result = repository.importBrokerReportHistory(report)
        val operations = dao.getOperationsForAccount("S25F9ZU")

        assertEquals(2, result.imported)
        assertEquals(2, operations.size)
        assertEquals(1, operations.count { it.operationType == "Пополнение" && it.price == 1_800.0 })
        assertEquals(1, operations.count { it.operationType == "Внутренний перевод входящий" && it.price == 800.0 })
        assertEquals(0, operations.count { it.sourceKey?.contains(":CASH:SBER:IIS:CASH:") == true })
    }

    @Test
    fun fullHistoryThenIncrementalPurchaseUpdatesCostBasisAndDuplicateImportIsIdempotent() = runBlocking {
        val firstReport = report(
            accountId = "S25F9ZU",
            closingCash = 100.0,
            assets = listOf(
                BrokerReportAsset(
                    name = "ABC", ticker = "ABC", isin = "RU000A",
                    openingQuantity = 0.0, closingQuantity = 10.0,
                    closingPrice = 110.0, closingValue = 1_100.0,
                    assetType = "Акция"
                )
            ),
            trades = listOf(
                trade("FULL-001", "И").copy(
                    tradeDate = LocalDate.parse("2026-10-10"),
                    settlementDate = LocalDate.parse("2026-10-12"),
                    quantity = 10.0, price = 100.0, grossAmount = 1_000.0,
                    brokerFee = 0.8, exchangeFee = 0.2
                )
            )
        ).copy(periodEnd = LocalDate.parse("2026-10-31"))

        val initial = repository.importAndReconcileBrokerReport(firstReport)
        val assetAfterFullHistory = dao.getAssetByTicker("ABC")!!
        assertEquals(1, initial.history.imported)
        assertEquals(10.0, assetAfterFullHistory.quantity, 0.000001)
        assertEquals(100.1, assetAfterFullHistory.averagePrice, 0.000001)

        val incrementalReport = report(
            accountId = "S25F9ZU",
            closingCash = 75.0,
            assets = listOf(
                BrokerReportAsset(
                    name = "ABC", ticker = "ABC", isin = "RU000A",
                    openingQuantity = 10.0, closingQuantity = 12.0,
                    closingPrice = 115.0, closingValue = 1_380.0,
                    assetType = "Акция"
                )
            ),
            trades = listOf(
                trade("INCR-002", "ЗО").copy(
                    tradeDate = LocalDate.parse("2026-11-05"),
                    settlementDate = LocalDate.parse("2026-11-06"),
                    quantity = 2.0, price = 120.0, grossAmount = 240.0,
                    brokerFee = 0.3, exchangeFee = 0.1
                )
            )
        ).copy(
            periodStart = LocalDate.parse("2026-11-01"),
            periodEnd = LocalDate.parse("2026-11-30")
        )

        val incremental = repository.importAndReconcileBrokerReport(incrementalReport)
        val expectedAverage = (1_000.0 + 1.0 + 240.0 + 0.4) / 12.0
        val afterIncremental = dao.getAssetByTicker("ABC")!!
        assertEquals(1, incremental.history.imported)
        assertEquals(0, incremental.history.unsettledSkipped)
        assertEquals(12.0, afterIncremental.quantity, 0.000001)
        assertEquals(expectedAverage, afterIncremental.averagePrice, 0.000001)

        val repeated = repository.importAndReconcileBrokerReport(incrementalReport)
        val afterRepeat = dao.getAssetByTicker("ABC")!!
        val accountTrades = dao.getOperationsForAccount("S25F9ZU")
            .filter { it.operationType == "Покупка" }

        assertEquals(0, repeated.history.imported)
        assertEquals(1, repeated.history.duplicates)
        assertEquals(12.0, afterRepeat.quantity, 0.000001)
        assertEquals(expectedAverage, afterRepeat.averagePrice, 0.000001)
        assertEquals(2, accountTrades.size)
        assertEquals(10.0, accountTrades.sumOf { if (it.sourceKey!!.contains("FULL-001")) it.quantity else 0.0 }, 0.000001)
        assertEquals(2.0, accountTrades.sumOf { if (it.sourceKey!!.contains("INCR-002")) it.quantity else 0.0 }, 0.000001)
        assertEquals(2, accountTrades.count { it.assetId == afterRepeat.id })
    }

    private fun report(
        accountId: String = "403RY0J",
        closingCash: Double = 100.0,
        plannedClosingCash: Double? = null,
        assets: List<BrokerReportAsset> = emptyList(),
        cashFlows: List<BrokerReportCashFlow> = emptyList(),
        trades: List<BrokerReportTrade> = emptyList()
    ) = SberBrokerReport(
        accountId = accountId,
        periodStart = LocalDate.parse("2026-10-01"),
        periodEnd = LocalDate.parse("2026-10-31"),
        openingCash = 50.0,
        cashCredits = cashFlows.sumOf { it.credit },
        cashDebits = cashFlows.sumOf { it.debit },
        closingCash = closingCash,
        assets = assets,
        cashFlows = cashFlows,
        trades = trades,
        plannedClosingCash = plannedClosingCash
    )

    private fun trade(number: String, status: String) = BrokerReportTrade(
        tradeDate = LocalDate.parse("2026-10-30"),
        settlementDate = LocalDate.parse("2026-11-02"),
        time = "10:54:54",
        name = "ABC",
        ticker = "ABC",
        side = "Покупка",
        quantity = 1.0,
        price = 10.0,
        grossAmount = 10.0,
        brokerFee = 0.1,
        exchangeFee = 0.1,
        dealNumber = number,
        status = status
    )

    @Test
    fun reimportCorrectsLegacyTradeTimestampSoSameDayDepositAppearsFirst() = runBlocking {
        val date = LocalDate.parse("2026-11-12")
        val depositTimestamp = date.atStartOfDay().toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        val tradeTime = "19:36:44"
        val expectedTradeTimestamp = brokerTradeTimestamp(date, tradeTime)

        // Simulate an older app import: the purchase was stored at midnight,
        // without an asset link, and therefore could not participate in FIFO cost basis.
        val legacyAssetId = dao.insertAsset(
            AssetEntity(
                ticker = "SU26246RMFS7", name = "ОФЗ", assetType = "Облигация",
                quantity = 3.0, averagePrice = 0.0, currentPrice = 805.59
            )
        )
        dao.insertOperation(
            OperationEntity(
                assetId = null,
                operationType = "Покупка",
                ticker = "SU26246RMFS7",
                quantity = 3.0,
                price = 805.59,
                commission = 1.66,
                operationDate = depositTimestamp,
                note = "Старая запись импорта",
                sourceKey = "SBER:18096556336",
                accountId = "S25F9ZU"
            )
        )

        val report = report(
            accountId = "S25F9ZU",
            cashFlows = listOf(
                BrokerReportCashFlow(
                    date = date,
                    description = "Зачисление д/с",
                    credit = 2_500.0,
                    debit = 0.0,
                    rowKey = "SBER:CASH:2026-11-12:Зачисление д/с:2500.0:0.0:0"
                )
            ),
            trades = listOf(
                trade("18096556336", "И").copy(
                    tradeDate = date,
                    settlementDate = LocalDate.parse("2026-11-13"),
                    time = tradeTime,
                    ticker = "SU26246RMFS7",
                    quantity = 3.0,
                    price = 805.59,
                    grossAmount = 2_416.77,
                    brokerFee = 1.45,
                    exchangeFee = 0.21
                )
            )
        )

        val result = repository.importBrokerReportHistory(report)
        val operations = dao.getOperationsForAccount("S25F9ZU")

        assertEquals(1, result.imported)
        assertEquals(1, result.duplicates)
        assertEquals(listOf("Пополнение", "Покупка"), operations.map { it.operationType })
        assertEquals(expectedTradeTimestamp, operations.single { it.operationType == "Покупка" }.operationDate)
        assertEquals(depositTimestamp, operations.single { it.operationType == "Пополнение" }.operationDate)
        val repairedTrade = dao.getOperationsForAsset(legacyAssetId).single()
        assertEquals(legacyAssetId, repairedTrade.assetId)
        assertEquals(3.0, repairedTrade.quantity, 0.000001)
        assertEquals(805.59, repairedTrade.price, 0.000001)
        assertEquals(1.66, repairedTrade.commission, 0.000001)
        assertEquals(805.59 + (1.66 / 3.0), calculateAverageCostFromCompleteHistory(
            dao.getOperationsForAsset(legacyAssetId), 3.0
        )!!, 0.000001)
    }


}

