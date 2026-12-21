package ru.mycapital.app.data

import androidx.room.withTransaction
import ru.mycapital.app.fifoTradeBookId
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Locale

// Sber reports can contain a concluded trade that has not settled by period end:
// "ЗО" = concluded during the period, with no obligation fulfilled yet. It is still
// a real buy/sell and must be imported; the planned outgoing balances reconcile it.
internal fun isImportableBrokerTrade(status: String): Boolean =
    status.trim().uppercase(Locale.ROOT) in setOf("И", "ЗИ", "ЗО")

/** Sber cash-flow rows carry a date only; trade rows also carry the execution time. */
internal fun brokerTradeTimestamp(date: java.time.LocalDate, time: String): Long {
    val executionTime = runCatching { LocalTime.parse(time.trim()) }.getOrDefault(LocalTime.MIDNIGHT)
    return date.atTime(executionTime).toInstant(ZoneOffset.UTC).toEpochMilli()
}

/** Prefer a recognized type from the latest broker security directory over stale local classification. */
internal fun resolveImportedAssetType(existingType: String, reportedType: String?): String {
    val reported = reportedType?.trim().orEmpty()
    return if (reported.isNotBlank() && !reported.equals("Другое", ignoreCase = true)) reported else existingType
}


private data class BrokerCashOperationIdentity(
    val operationType: String,
    val operationDate: Long,
    val amountCents: Long
)

private fun brokerCashFlowIdentity(
    flow: BrokerReportCashFlow,
    accountId: String
): BrokerCashOperationIdentity? {
    val typeAndAmount = when (flow.kind) {
        BrokerCashFlowKind.DEPOSIT -> "Пополнение" to flow.credit
        BrokerCashFlowKind.INTERNAL_TRANSFER -> {
            val transfer = flow.internalTransfer ?: return null
            if (accountId != transfer.fromAccountId && accountId != transfer.toAccountId) return null
            when {
                flow.credit > 0.0 && flow.debit == 0.0 && accountId == transfer.toAccountId ->
                    "Внутренний перевод входящий" to flow.credit
                flow.debit > 0.0 && flow.credit == 0.0 && accountId == transfer.fromAccountId ->
                    "Внутренний перевод исходящий" to flow.debit
                else -> return null
            }
        }
        else -> return null
    }
    val amount = typeAndAmount.second
    if (!amount.isFinite() || amount <= 0.0) return null
    return BrokerCashOperationIdentity(
        operationType = typeAndAmount.first,
        operationDate = flow.date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
        amountCents = kotlin.math.round(amount * 100.0).toLong()
    )
}

private fun brokerCashOperationIdentity(operation: OperationEntity): BrokerCashOperationIdentity? {
    if (operation.operationType != "Пополнение" &&
        operation.operationType != "Внутренний перевод входящий" &&
        operation.operationType != "Внутренний перевод исходящий"
    ) return null
    val amount = operation.quantity * operation.price
    if (!amount.isFinite() || amount <= 0.0) return null
    return BrokerCashOperationIdentity(
        operationType = operation.operationType,
        operationDate = operation.operationDate,
        amountCents = kotlin.math.round(amount * 100.0).toLong()
    )
}

private fun isIisRegisterCashOperation(sourceKey: String?): Boolean =
    sourceKey?.contains(":CASH:SBER:IIS:CASH:") == true ||
        sourceKey?.startsWith("SBER:IIS:CASH:") == true


/**
 * Calculates the remaining acquisition cost using the same FIFO lot convention
 * as sale history and realized-profit calculations. Books are isolated by
 * brokerage account and ticker. Returns null when the recorded trades do not
 * fully explain the current aggregate position.
 */
internal fun calculateAverageCostFromCompleteHistory(
    operations: List<OperationEntity>,
    expectedQuantity: Double
): Double? {
    val epsilon = 0.0000001
    if (!expectedQuantity.isFinite() || expectedQuantity < 0.0) return null

    data class BookKey(val bookId: String, val ticker: String)
    data class Lot(var quantity: Double, val unitCost: Double)
    val lotsByBook = mutableMapOf<BookKey, ArrayDeque<Lot>>()


    operations.sortedWith(compareBy<OperationEntity> { it.operationDate }.thenBy { it.id })
        .forEach { operation ->
            if (operation.operationType != "Покупка" && operation.operationType != "Продажа") return@forEach
            val ticker = operation.ticker?.trim()?.uppercase(java.util.Locale.ROOT).orEmpty()
            val quantity = operation.quantity
            val price = operation.price
            val commission = operation.commission
            if (ticker.isBlank() || !quantity.isFinite() || quantity <= 0.0 ||
                !price.isFinite() || price < 0.0 ||
                !commission.isFinite() || commission < 0.0
            ) return null

            val lots = lotsByBook.getOrPut(BookKey(fifoTradeBookId(operation), ticker)) { ArrayDeque() }
            if (operation.operationType == "Покупка") {
                val grossCost = quantity * price
                val totalCost = grossCost + commission
                val unitCost = totalCost / quantity
                if (!grossCost.isFinite() || !totalCost.isFinite() || !unitCost.isFinite()) return null
                lots.addLast(Lot(quantity, unitCost))
            } else {
                val grossProceeds = quantity * price
                val netProceeds = grossProceeds - commission
                if (!grossProceeds.isFinite() || !netProceeds.isFinite() || netProceeds < 0.0) return null
                val available = lots.sumOf { it.quantity }
                if (!available.isFinite() || available + epsilon < quantity) return null

                var remaining = quantity
                while (remaining > epsilon && lots.isNotEmpty()) {
                    val lot = lots.first()
                    val matched = minOf(remaining, lot.quantity)
                    lot.quantity -= matched
                    remaining -= matched
                    if (lot.quantity <= epsilon) lots.removeFirst()
                }
            }
        }

    val remainingQuantity = lotsByBook.values.sumOf { lots -> lots.sumOf { it.quantity } }
    val remainingCost = lotsByBook.values.sumOf { lots -> lots.sumOf { it.quantity * it.unitCost } }
    if (!remainingQuantity.isFinite() || !remainingCost.isFinite()) return null
    if (kotlin.math.abs(remainingQuantity - expectedQuantity) > maxOf(epsilon, expectedQuantity * 0.000001)) {
        return null
    }
    return if (remainingQuantity > epsilon) remainingCost / remainingQuantity else 0.0
}

class PortfolioRepository(private val database: PortfolioDatabase) {
    private val dao = database.portfolioDao()


    data class BrokerHistoryImportResult(
        val imported: Int,
        val duplicates: Int,
        val unsettledSkipped: Int,
        val payoutsImported: Int
    )


    data class BrokerSnapshotReconciliationResult(
        val matchedAssets: Int,
        val unmatchedReportAssets: Int,
        val previousCash: Double,
        val resultingCash: Double,
        val snapshotApplied: Boolean,
        val externalFlowAttributionTimestamp: Long?
    )

    private data class BrokerCashOpeningDecision(
        val snapshotApplied: Boolean,
        val externalFlowAttributionTimestamp: Long?
    )

    /**
     * A stale statement cannot replace live balances, but its missing cash-flow
     * rows still belong to the time when the latest accepted statement changed
     * the live snapshot. If that daily snapshot already exists, history import
     * repairs its externalFlow; otherwise the next daily snapshot will include it.
     * A correction for the same statement period is not re-attributed.
     */
    private suspend fun recordBrokerCashOpeningIfNotOlder(report: SberBrokerReport): BrokerCashOpeningDecision {
        val latestOpening = dao.getBrokerCashOpenings(report.accountId)
            .mapNotNull { opening ->
                runCatching { LocalDate.parse(opening.periodEnd) }.getOrNull()?.let { it to opening }
            }
            .maxWithOrNull(
                compareBy<Pair<LocalDate, BrokerCashOpeningEntity>> { it.first }
                    .thenBy { it.second.importedAt }
            )
        val latestPeriodEnd = latestOpening?.first
        if (latestPeriodEnd != null && report.periodEnd.isBefore(latestPeriodEnd)) {
            return BrokerCashOpeningDecision(
                snapshotApplied = false,
                externalFlowAttributionTimestamp = latestOpening.second.importedAt
            )
        }

        val samePeriodCorrection = latestPeriodEnd != null && report.periodEnd == latestPeriodEnd
        val importedAt = if (samePeriodCorrection) {
            latestOpening.second.importedAt
        } else {
            System.currentTimeMillis()
        }
        dao.upsertBrokerCashOpening(
            BrokerCashOpeningEntity(
                accountId = report.accountId,
                periodStart = report.periodStart.toString(),
                openingCash = report.openingCash,
                periodEnd = report.periodEnd.toString(),
                importedAt = importedAt
            )
        )
        return BrokerCashOpeningDecision(
            snapshotApplied = true,
            externalFlowAttributionTimestamp = if (samePeriodCorrection) null else importedAt
        )
    }

    suspend fun reconcileBrokerReportSnapshot(report: SberBrokerReport): BrokerSnapshotReconciliationResult {
        var matched = 0
        var unmatched = 0
        var previousCash = 0.0
        var resultingCash = 0.0
        var snapshotApplied = false
        var externalFlowAttributionTimestamp: Long? = null
        database.withTransaction {
            if (dao.getBrokerAccount(report.accountId) == null) {
                dao.upsertBrokerAccount(
                    BrokerAccountEntity(
                        accountId = report.accountId,
                        displayName = "Договор ••••" + report.accountId.takeLast(4),
                        accountType = "Не указан"
                    )
                )
            }
            dao.ensureCashBalance(CashBalanceEntity())
            previousCash = dao.getCashBalance() ?: 0.0

            // Importing an old report is useful for missing ledger history, but its
            // closing balances must not overwrite a newer snapshot for this account.
            val openingDecision = recordBrokerCashOpeningIfNotOlder(report)
            externalFlowAttributionTimestamp = openingDecision.externalFlowAttributionTimestamp
            if (!openingDecision.snapshotApplied) {
                resultingCash = previousCash
                return@withTransaction
            }
            snapshotApplied = true

            // Keep one absolute cash snapshot per brokerage agreement. The first
            // imported agreement establishes the baseline; additional agreements
            // are added, and later imports replace only that agreement's amount.
            val knownAccountCash = dao.getBrokerAccountCashAccounts()
            val oldAccountCash = dao.getBrokerAccountCash(report.accountId)
            // Prefer Sber's planned outgoing balance when unsettled transactions exist.
            // This keeps cash and securities on the same post-settlement basis.
            val snapshotCash = report.plannedClosingCash ?: report.closingCash
            resultingCash = if (oldAccountCash != null) {
                previousCash - oldAccountCash.balance + snapshotCash
            } else if (knownAccountCash.isEmpty()) {
                snapshotCash
            } else {
                previousCash + snapshotCash
            }
            dao.upsertBrokerAccountCash(BrokerAccountCashEntity(report.accountId, snapshotCash))
            dao.updateCashBalance(resultingCash.coerceAtLeast(0.0))

            val oldAccountAssets = dao.getBrokerAccountAssets(report.accountId)
                .associateBy { normalizeAssetTicker(it.ticker) }
            val existingAssets = dao.getAssets()
            val existingAssetsByTicker = existingAssets.groupBy { normalizeAssetTicker(it.ticker) }
            val ambiguousAssetTickers = existingAssetsByTicker.filterValues { it.size != 1 }.keys
            val currentAssets = existingAssetsByTicker
                .mapNotNull { (ticker, matches) -> matches.singleOrNull()?.let { ticker to it } }
                .toMap()
                .toMutableMap()
            val reportAssets = report.assets
                .filter { it.ticker.isNotBlank() }
                .groupBy { it.ticker.trim().uppercase() }
                .mapValues { (_, rows) ->
                    rows.first().copy(closingQuantity = rows.sumOf { it.effectiveQuantity })
                }
            val isFirstAccountSnapshot = knownAccountCash.isEmpty()

            // A first snapshot must be able to initialize an empty app. Create missing
            // portfolio instruments from the broker's security directory before applying
            // account-scoped quantities; otherwise every valid report row is counted as
            // unmatched and the user sees cash but no assets.
            reportAssets.forEach { (ticker, row) ->
                if (ticker !in currentAssets && ticker !in ambiguousAssetTickers && row.closingQuantity > 0.0) {
                    val type = row.assetType
                    val id = dao.insertAsset(
                        AssetEntity(
                            ticker = ticker,
                            name = row.name,
                            assetType = type,
                            quantity = 0.0,
                            // The holdings snapshot contains market value, not acquisition cost.
                            // Leave cost basis unknown rather than inventing an average purchase price.
                            averagePrice = 0.0,
                            currentPrice = row.closingPrice
                        )
                    )
                    currentAssets[ticker] = AssetEntity(
                        id = id,
                        ticker = ticker,
                        name = row.name,
                        assetType = type,
                        quantity = 0.0,
                        averagePrice = 0.0,
                        currentPrice = row.closingPrice
                    )
                }
            }

            // Quantities in AssetEntity are portfolio-wide. Apply only the delta
            // belonging to this agreement, so importing IIS-3 cannot overwrite
            // positions already reconciled from the main brokerage account.
            (oldAccountAssets.keys + reportAssets.keys).forEach { ticker ->
                val asset = currentAssets[ticker]
                val reportRow = reportAssets[ticker]
                if (asset == null) {
                    if (reportRow != null && reportRow.closingQuantity > 0.0) unmatched++
                    return@forEach
                }
                if (reportRow != null) matched++
                val oldQuantity = oldAccountAssets[ticker]?.quantity ?: 0.0
                val newQuantity = reportRow?.closingQuantity ?: 0.0
                val nextQuantity = if (isFirstAccountSnapshot) {
                    reportRow?.closingQuantity ?: asset.quantity
                } else {
                    (asset.quantity - oldQuantity + newQuantity).coerceAtLeast(0.0)
                }
                dao.updateAsset(
                    asset.copy(
                        quantity = nextQuantity,
                        assetType = resolveImportedAssetType(asset.assetType, reportRow?.assetType),
                        currentPrice = reportRow?.closingPrice?.takeIf { it > 0.0 } ?: asset.currentPrice,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }

            dao.deleteBrokerAccountAssets(report.accountId)
            dao.upsertBrokerAccountAssets(
                reportAssets.map { (ticker, row) ->
                    BrokerAccountAssetEntity(report.accountId, ticker, row.closingQuantity)
                }
            )
        }
        return BrokerSnapshotReconciliationResult(
            matchedAssets = matched,
            unmatchedReportAssets = unmatched,
            previousCash = previousCash,
            resultingCash = resultingCash.coerceAtLeast(0.0),
            snapshotApplied = snapshotApplied,
            externalFlowAttributionTimestamp = externalFlowAttributionTimestamp
        )
    }

    data class BrokerReportImportAndReconciliationResult(
        val reconciliation: BrokerSnapshotReconciliationResult,
        val history: BrokerHistoryImportResult
    )

    /**
     * Applies the holdings/cash snapshot first, then imports the statement's
     * transaction and payout history. Both steps run in one Room transaction.
     */
    suspend fun importAndReconcileBrokerReport(
        report: SberBrokerReport
    ): BrokerReportImportAndReconciliationResult = database.withTransaction {
        val reconciliation = reconcileBrokerReportSnapshot(report)
        val history = importBrokerReportHistory(
            report,
            externalFlowAttributionTimestamp = reconciliation.externalFlowAttributionTimestamp
        )
        BrokerReportImportAndReconciliationResult(reconciliation, history)
    }

    suspend fun importBrokerReportHistory(
        report: SberBrokerReport,
        externalFlowAttributionTimestamp: Long? = null
    ): BrokerHistoryImportResult {
        var imported = 0
        var duplicates = 0
        var unsettledSkipped = 0
        var payoutsImported = 0
        var newlyImportedExternalFlow = 0.0
        database.withTransaction {
            // Older app versions imported IIS tax-register rows alongside the same
            // general cash-operation rows. Re-imports must repair those existing
            // duplicates, but only when the current report proves an equivalent row
            // exists in its general cash-operation table. Register-only contributions
            // are retained, and equal-valued genuine repeated deposits keep their count.
            val generalCashFlowCounts = report.cashFlows
                .asSequence()
                .filter { it.rowKey.startsWith("SBER:CASH:") }
                .mapNotNull { brokerCashFlowIdentity(it, report.accountId) }
                .groupingBy { it }
                .eachCount()
            if (generalCashFlowCounts.isNotEmpty()) {
                val removedCounts = mutableMapOf<BrokerCashOperationIdentity, Int>()
                dao.getOperationsForAccount(report.accountId)
                    .filter { isIisRegisterCashOperation(it.sourceKey) }
                    .forEach { operation ->
                        val identity = brokerCashOperationIdentity(operation) ?: return@forEach
                        val allowed = generalCashFlowCounts[identity] ?: 0
                        val alreadyRemoved = removedCounts.getOrDefault(identity, 0)
                        if (alreadyRemoved < allowed) {
                            dao.deleteOperationById(operation.id)
                            removedCounts[identity] = alreadyRemoved + 1
                            duplicates++
                        }
                    }
            }
            if (dao.getBrokerAccount(report.accountId) == null) {
                dao.upsertBrokerAccount(
                    BrokerAccountEntity(
                        accountId = report.accountId,
                        displayName = "Договор ••••" + report.accountId.takeLast(4),
                        accountType = "Не указан"
                    )
                )
            }
            val assetsByTicker = dao.getAssets().groupBy { normalizeAssetTicker(it.ticker) }
                .mapNotNull { (ticker, matches) -> matches.singleOrNull()?.let { ticker to it } }
                .toMap()
            report.cashFlows.forEach { flow ->
                val kind = flow.kind
                if (kind == BrokerCashFlowKind.IGNORE) return@forEach
                val amount = when (kind) {
                    BrokerCashFlowKind.DEPOSIT, BrokerCashFlowKind.DIVIDEND, BrokerCashFlowKind.COUPON, BrokerCashFlowKind.REDEMPTION, BrokerCashFlowKind.AMORTIZATION -> flow.credit
                    BrokerCashFlowKind.WITHDRAWAL -> flow.debit
                    BrokerCashFlowKind.INTERNAL_TRANSFER -> {
                        val transfer = flow.internalTransfer ?: return@forEach
                        if (report.accountId != transfer.fromAccountId && report.accountId != transfer.toAccountId) return@forEach
                        if (flow.credit > 0.0 && flow.debit == 0.0 && report.accountId == transfer.toAccountId) flow.credit
                        else if (flow.debit > 0.0 && flow.credit == 0.0 && report.accountId == transfer.fromAccountId) flow.debit
                        else return@forEach
                    }
                    else -> 0.0
                }
                if (amount <= 0.0) return@forEach
                val operationType = when (kind) {
                    BrokerCashFlowKind.DEPOSIT -> "Пополнение"
                    BrokerCashFlowKind.WITHDRAWAL -> "Вывод"
                    BrokerCashFlowKind.DIVIDEND -> "Дивиденд"
                    BrokerCashFlowKind.COUPON -> "Купон"
                    BrokerCashFlowKind.REDEMPTION -> "Погашение"
                    BrokerCashFlowKind.AMORTIZATION -> "Амортизация"
                    BrokerCashFlowKind.INTERNAL_TRANSFER ->
                        if (flow.credit > 0.0) "Внутренний перевод входящий" else "Внутренний перевод исходящий"
                    else -> return@forEach
                }
                val payout = kind == BrokerCashFlowKind.DIVIDEND || kind == BrokerCashFlowKind.COUPON || kind == BrokerCashFlowKind.REDEMPTION || kind == BrokerCashFlowKind.AMORTIZATION
                val ticker = if (payout) flow.ticker else "RUB"
                val note = when (kind) {
                    BrokerCashFlowKind.DIVIDEND ->
                        if (flow.description.contains("налог удержан", true))
                            "Чистая сумма по брокерскому отчёту; налог удержан, точная сумма налога не указана"
                        else "Чистая сумма по брокерскому отчёту; налоговая разбивка не указана"
                    BrokerCashFlowKind.COUPON ->
                        "Сумма зачисления по брокерскому отчёту; налоговая разбивка не указана"
                    BrokerCashFlowKind.REDEMPTION ->
                        "Погашение по брокерскому отчёту: ${flow.description}"
                    BrokerCashFlowKind.AMORTIZATION ->
                        "Амортизация по брокерскому отчёту: ${flow.description}"
                    else -> "Импорт из брокерского отчёта: ${flow.description}"
                }
                val scopedFlowKey = flow.rowKey.removePrefix("SBER:CASH:").removePrefix("CASH:")
                val scopedSourceKey = "SBER:${report.accountId}:CASH:$scopedFlowKey"
                if (payout) {
                    // A credited broker-report row is evidence of receipt. The report
                    // supplies the net credit, but may not disclose gross or withheld tax.
                    // Keep that net amount separately instead of inventing a gross/tax split.
                    // Payout identity has been account-scoped since this import path
                    // was introduced. Never promote an unscoped parser key: it could
                    // belong to an identical row from another brokerage account.
                    val payoutSourceKey = "SBER:${report.accountId}:PAYOUT:$scopedFlowKey"
                    // Older app builds could persist payout rows with the parser's
                    // unscoped key. Treat both historical forms as already imported;
                    // do not manufacture a second payout when re-reading an old report.
                    val legacyPayoutKeys = listOf(flow.rowKey, "SBER:PAYOUT:$scopedFlowKey")
                    val existingPayout = dao.getPayoutBySourceKey(payoutSourceKey)
                        ?: legacyPayoutKeys.firstNotNullOfOrNull { dao.getPayoutBySourceKey(it) }
                    if (existingPayout == null) {
                        val receivedAt = flow.date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
                        val payoutAssetId = ticker?.let { symbol -> assetsByTicker[normalizeAssetTicker(symbol)]?.id }
                        val payoutId = dao.insertPayout(
                            PayoutEntity(
                                assetId = payoutAssetId,
                                ticker = ticker ?: "—",
                                payoutType = operationType,
                                amountPerUnit = 0.0,
                                quantity = 0.0,
                                totalAmount = 0.0,
                                taxAmount = 0.0,
                                expectedDate = null,
                                actualDate = receivedAt,
                                status = "RECEIVED",
                                sourceKey = payoutSourceKey,
                                reportedNetAmount = amount
                            )
                        )
                        if (payoutId != -1L) payoutsImported++
                    }
                }
                val row = OperationEntity(
                    assetId = ticker?.let { symbol -> assetsByTicker[symbol.uppercase()]?.id },
                    operationType = operationType,
                    ticker = ticker,
                    quantity = 1.0,
                    price = amount,
                    commission = 0.0,
                    operationDate = flow.date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
                    note = note,
                    sourceKey = scopedSourceKey,
                    accountId = report.accountId,
                    externalFlowAttributionAt = if (
                        operationType == "Пополнение" || operationType == "Вывод"
                    ) externalFlowAttributionTimestamp else null
                )
                // Older app versions used an unscoped key. Respect it during upgrade
                // so re-importing an old statement cannot create a duplicate.
                val scopedDuplicate = dao.getOperationBySourceKey(scopedSourceKey)
                val legacyDuplicate = dao.getOperationBySourceKey(flow.rowKey)
                val legacyDuplicateMatchesAccount = legacyDuplicate != null &&
                    (legacyDuplicate.accountId == null || legacyDuplicate.accountId == report.accountId)
                if (scopedDuplicate != null || legacyDuplicateMatchesAccount) {
                    duplicates++
                } else {
                    val id = dao.insertImportedOperation(row)
                    if (id == -1L) {
                        duplicates++
                    } else {
                        imported++
                        when (operationType) {
                            "Пополнение" -> newlyImportedExternalFlow += amount
                            "Вывод" -> newlyImportedExternalFlow -= amount
                        }
                    }
                }
            }
            if (
                externalFlowAttributionTimestamp != null &&
                newlyImportedExternalFlow.isFinite() &&
                kotlin.math.abs(newlyImportedExternalFlow) > 0.0000001
            ) {
                val alreadyCapturedSnapshot =
                    dao.getFirstPortfolioSnapshotAtOrAfter(externalFlowAttributionTimestamp)
                if (alreadyCapturedSnapshot != null) {
                    dao.addExternalFlowToPortfolioSnapshot(
                        alreadyCapturedSnapshot.dateKey,
                        newlyImportedExternalFlow
                    )
                }
            }
            report.trades.forEach { trade ->
                // Only the explicit fully executed status is imported. Other codes may
                // represent unsettled, partially settled or pending obligations.
                if (!isImportableBrokerTrade(trade.status)) {
                    unsettledSkipped++
                    return@forEach
                }
                val isBuy = trade.side.contains("Покуп", ignoreCase = true)
                val isSell = trade.side.contains("Прод", ignoreCase = true)
                if (!isBuy && !isSell) {
                    unsettledSkipped++
                    return@forEach
                }
                val scopedSourceKey = "SBER:${report.accountId}:TRADE:${trade.sourceKey.removePrefix("SBER:")}"
                val row = OperationEntity(
                    assetId = assetsByTicker[normalizeAssetTicker(trade.ticker)]?.id,
                    operationType = if (isBuy) "Покупка" else "Продажа",
                    ticker = trade.ticker.uppercase(),
                    quantity = trade.quantity,
                    price = trade.price,
                    commission = trade.totalFee,
                    operationDate = brokerTradeTimestamp(trade.tradeDate, trade.time),
                    settlementDate = trade.settlementDate.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
                    note = "Импорт из брокерского отчёта; сделка № ${trade.dealNumber}",
                    sourceKey = scopedSourceKey,
                    accountId = report.accountId
                )
                val settlementTimestamp = trade.settlementDate.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
                val scopedDuplicate = dao.getOperationBySourceKey(scopedSourceKey)
                val legacyDuplicate = dao.getOperationBySourceKey(trade.sourceKey)
                val legacyDuplicateMatchesAccount = legacyDuplicate != null &&
                    (legacyDuplicate.accountId == null || legacyDuplicate.accountId == report.accountId)
                if (scopedDuplicate != null) {
                    dao.repairImportedTrade(
                        operationId = scopedDuplicate.id,
                        assetId = row.assetId,
                        ticker = row.ticker ?: trade.ticker.uppercase(),
                        quantity = row.quantity,
                        price = row.price,
                        commission = row.commission,
                        operationDate = row.operationDate,
                        settlementDate = settlementTimestamp,
                        note = row.note,
                        accountId = report.accountId
                    )
                    duplicates++
                } else if (legacyDuplicateMatchesAccount) {
                    // Upgrade older imports in place only when the old row is known
                    // to belong to this account (or has no account identity to disambiguate).
                    // Crucially, restore its asset link so it participates in FIFO cost basis.
                    dao.repairImportedTrade(
                        operationId = legacyDuplicate!!.id,
                        assetId = row.assetId,
                        ticker = row.ticker ?: trade.ticker.uppercase(),
                        quantity = row.quantity,
                        price = row.price,
                        commission = row.commission,
                        operationDate = row.operationDate,
                        settlementDate = settlementTimestamp,
                        note = row.note,
                        accountId = report.accountId
                    )
                    duplicates++
                } else {
                    val id = dao.insertImportedOperation(row)
                    if (id == -1L) {
                        dao.updateOperationTimestamps(scopedSourceKey, brokerTradeTimestamp(trade.tradeDate, trade.time), settlementTimestamp)
                        duplicates++
                    } else imported++
                }
            }

            // Rebuild average acquisition cost only when the stored trade history
            // fully explains the current snapshot quantity. If the statement starts
            // after the first purchase, keep the existing value rather than publish
            // a misleading partial-period average.
            assetsByTicker.values.forEach { asset ->
                val history = dao.getOperationsForAsset(asset.id)
                val calculatedAverage = calculateAverageCostFromCompleteHistory(history, asset.quantity)
                if (calculatedAverage != null) {
                    dao.updateAsset(
                        asset.copy(
                            averagePrice = calculatedAverage,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
        return BrokerHistoryImportResult(imported, duplicates, unsettledSkipped, payoutsImported)
    }

    suspend fun recordTrade(
        assetId: Long,
        isBuy: Boolean,
        quantity: Double,
        price: Double,
        commission: Double = 0.0,
        note: String = ""
    ) {
        require(quantity.isFinite() && quantity > 0.0) { "Количество должно быть конечным и больше нуля" }
        require(price.isFinite() && price >= 0.0) { "Цена должна быть конечной и неотрицательной" }
        require(commission.isFinite() && commission >= 0.0) { "Комиссия должна быть конечной и неотрицательной" }

        database.withTransaction {
            dao.ensureCashBalance(CashBalanceEntity())
            val cash = dao.getCashBalance() ?: 0.0
            val grossAmount = quantity * price
            require(grossAmount.isFinite()) { "Сумма сделки выходит за допустимый диапазон" }

            val nextCash = if (isBuy) {
                val totalCost = grossAmount + commission
                require(totalCost.isFinite()) { "Стоимость покупки выходит за допустимый диапазон" }
                require(cash.isFinite() && (cash - totalCost).isFinite()) { "Остаток денежных средств некорректен" }
                require(cash + 0.0000001 >= totalCost) {
                    "Недостаточно свободных денег. Нужно ${"%.2f".format(java.util.Locale.US, totalCost)} ₽, доступно ${"%.2f".format(java.util.Locale.US, cash)} ₽"
                }
                (cash - totalCost).coerceAtLeast(0.0)
            } else {
                val proceeds = grossAmount - commission
                require(proceeds.isFinite() && proceeds >= 0.0) { "Сумма продажи после комиссии некорректна" }
                require(cash.isFinite() && (cash + proceeds).isFinite()) { "Остаток денежных средств некорректен" }
                cash + proceeds
            }

            val asset = requireNotNull(dao.getAsset(assetId)) { "Актив не найден" }
            val nextQuantity = if (isBuy) asset.quantity + quantity else asset.quantity - quantity
            require(nextQuantity.isFinite() && nextQuantity >= -0.0000001) { "Количество после сделки некорректно или недостаточно для продажи" }

            val fallbackAverage = when {
                nextQuantity <= 0.0000001 -> 0.0
                isBuy -> ((asset.quantity * asset.averagePrice) + grossAmount + commission) / nextQuantity
                else -> asset.averagePrice
            }

            dao.updateCashBalance(nextCash)
            dao.insertOperation(
                OperationEntity(
                    assetId = asset.id,
                    operationType = if (isBuy) "Покупка" else "Продажа",
                    ticker = asset.ticker,
                    quantity = quantity,
                    price = price,
                    commission = commission,
                    note = note
                )
            )
            // When the complete trade history is available, keep the stored
            // average price aligned with the FIFO basis shown in asset details.
            // For manually entered opening positions without full history, retain
            // the existing basis and its established weighted update behavior.
            val fifoAverage = calculateAverageCostFromCompleteHistory(
                dao.getOperationsForAsset(asset.id),
                nextQuantity.coerceAtLeast(0.0)
            )
            dao.updateAsset(
                asset.copy(
                    quantity = nextQuantity.coerceAtLeast(0.0),
                    averagePrice = fifoAverage ?: fallbackAverage,
                    currentPrice = price,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun recordCashFlow(isDeposit: Boolean, amount: Double, note: String = "") {
        require(amount.isFinite() && amount > 0.0) { "Сумма должна быть конечной и больше нуля" }
        database.withTransaction {
            dao.ensureCashBalance(CashBalanceEntity())
            val current = dao.getCashBalance() ?: 0.0
            require(current.isFinite()) { "Текущий денежный остаток некорректен" }
            val next = if (isDeposit) current + amount else current - amount
            require(next.isFinite() && next >= -0.0000001) { "Недостаточно свободных денег или сумма выходит за допустимый диапазон" }
            dao.updateCashBalance(next.coerceAtLeast(0.0))
            dao.insertOperation(
                OperationEntity(
                    assetId = null,
                    operationType = if (isDeposit) "Пополнение" else "Вывод",
                    ticker = "RUB",
                    quantity = 1.0,
                    price = amount,
                    commission = 0.0,
                    note = note
                )
            )
        }
    }

    /**
     * Confirms an existing expected payout. The transaction and status guard make
     * cash crediting idempotent: a payout can be credited only once.
     */
    suspend fun confirmPayoutReceived(payoutId: Long, taxAmount: Double, receivedAt: Long = System.currentTimeMillis()): Boolean {
        require(taxAmount.isFinite() && taxAmount >= 0.0) { "Налог не может быть отрицательным" }
        return database.withTransaction {
            val payout = requireNotNull(dao.getPayoutById(payoutId)) { "Выплата не найдена" }
            if (payout.status == "RECEIVED") return@withTransaction false
            require(payout.status in setOf("EXPECTED", "ANNOUNCED", "RECOMMENDED", "FORECAST")) {
                "Можно подтвердить только объявленную или ожидаемую выплату"
            }
            val net = calculatePayoutNetAmount(payout.totalAmount, taxAmount)
            dao.updatePayout(payout.copy(taxAmount = taxAmount, actualDate = receivedAt, status = "RECEIVED"))
            dao.ensureCashBalance(CashBalanceEntity())
            val current = dao.getCashBalance() ?: 0.0
            require(current.isFinite() && (current + net).isFinite()) { "Остаток денежных средств некорректен" }
            dao.updateCashBalance(current + net)
            dao.insertOperation(
                OperationEntity(
                    assetId = payout.assetId,
                    operationType = payout.payoutType,
                    ticker = payout.ticker,
                    quantity = payout.quantity,
                    price = payout.amountPerUnit,
                    commission = taxAmount,
                    operationDate = receivedAt,
                    note = "Фактически получено; после налога: ${"%.2f".format(java.util.Locale.US, net)} ₽",
                    sourceKey = payout.sourceKey
                )
            )
            true
        }
    }

    suspend fun recordPayout(
        assetId: Long?,
        ticker: String,
        payoutType: String,
        amountPerUnit: Double,
        quantity: Double,
        taxAmount: Double,
        isReceived: Boolean,
        expectedDate: Long? = null
    ) {
        require(ticker.isNotBlank()) { "Укажите тикер" }
        require(payoutType == "Дивиденд" || payoutType == "Купон") { "Неизвестный тип выплаты" }
        require(amountPerUnit.isFinite() && amountPerUnit > 0.0) { "Сумма на единицу должна быть конечной и больше нуля" }
        require(quantity.isFinite() && quantity > 0.0) { "Количество должно быть конечным и больше нуля" }
        require(taxAmount.isFinite() && taxAmount >= 0.0) { "Налог должен быть конечным и неотрицательным" }
        val gross = amountPerUnit * quantity
        require(gross.isFinite()) { "Сумма выплаты выходит за допустимый диапазон" }
        require(taxAmount <= gross) { "Налог не может превышать сумму выплаты" }
        if (!isReceived) require(expectedDate != null) { "Укажите дату ожидаемой выплаты" }
        val now = System.currentTimeMillis()

        database.withTransaction {
            dao.insertPayout(
                PayoutEntity(
                    assetId = assetId,
                    ticker = ticker.trim().uppercase(),
                    payoutType = payoutType,
                    amountPerUnit = amountPerUnit,
                    quantity = quantity,
                    totalAmount = gross,
                    taxAmount = taxAmount,
                    expectedDate = if (isReceived) null else expectedDate,
                    actualDate = if (isReceived) now else null,
                    status = if (isReceived) "RECEIVED" else "EXPECTED"
                )
            )
            if (isReceived) {
                dao.ensureCashBalance(CashBalanceEntity())
                val net = gross - taxAmount
                val current = dao.getCashBalance() ?: 0.0
                require(current.isFinite() && (current + net).isFinite()) { "Остаток денежных средств некорректен" }
                dao.updateCashBalance(current + net)
                dao.insertOperation(
                    OperationEntity(
                        assetId = assetId,
                        operationType = payoutType,
                        ticker = ticker.trim().uppercase(),
                        quantity = quantity,
                        price = amountPerUnit,
                        commission = taxAmount,
                        note = "Фактически получено; после налога: ${"%.2f".format(java.util.Locale.US, net)} ₽"
                    )
                )
            }
        }
    }
}
