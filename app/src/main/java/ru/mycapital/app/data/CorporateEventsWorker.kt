package ru.mycapital.app.data

import android.content.Context
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun normalizeDividendTicker(value: String): String = value.trim().uppercase(java.util.Locale.ROOT)

class CorporateEventsWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        setProgress(Data.Builder().putString("summary", "Синхронизация выплат: запускаю проверку портфеля…").build())
        val database = PortfolioDatabase.getInstance(applicationContext)
        val dao = database.portfolioDao()
        val assets = dao.getAssets().filter { it.quantity > 0.0 }
        val equities = assets.filterNot {
            isBondInstrument(it.ticker, it.name, it.assetType)
        }
        // Bond coupon synchronization must still run when the portfolio has no equities.
        var transientFailures = 0
        var importedDividends = 0
        var matchedDividends = 0
        var feedEvents = 0
        var providerDividendEvents = emptyList<DividendCalendarEvent>()
        var historyForecastsSaved = 0
        val errors = mutableListOf<String>()

        if (equities.isNotEmpty()) {
        try {
            setProgress(Data.Builder().putString("summary", "Синхронизация выплат: загружаю календарь Long/Short…").build())
            val fetchedEvents = LongShortDividendClient().getUpcomingDividends()
            // An unexpectedly empty feed is treated as a source error: preserve the last
            // good cache instead of deleting all dividends because of a temporary outage.
            if (fetchedEvents.isEmpty()) throw java.io.IOException("Источник вернул 0 предстоящих дивидендов")
            val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/Moscow"))
            // Add issuer-confirmed announcements that may not yet be present in the public feed.
            val events = removeSupersededDividendForecasts(mergeOfficialDividendAnnouncements(fetchedEvents, today))
            providerDividendEvents = events
            val operationsByAssetId = equities.associate { asset -> asset.id to dao.getOperationsForAsset(asset.id) }
            feedEvents = events.size
            setProgress(Data.Builder().putString("summary", "Long/Short: получено событий $feedEvents; проверяю совпадения с тикерами портфеля…").build())
            val byTicker = equities.associateBy { normalizeDividendTicker(it.ticker) }
            // Keep provider forecasts for the next two years so the next calendar
            // year's expected dividends (not only the current year's) remain visible.
            val matched = events.filter { event ->
                normalizeDividendTicker(event.ticker) in byTicker &&
                    isWithinDividendForecastHorizon(event, today)
            }
            matchedDividends = matched.size
            // Never erase the cache when the feed is valid but does not contain any
            // portfolio ticker: this can happen after a provider schema/ticker change.
            if (matched.isEmpty()) {
                val portfolioTickers = equities.joinToString(", ") { it.ticker }
                throw java.io.IOException(
                    "Выгрузка содержит $feedEvents событий, но ни одно не совпало с тикерами портфеля ($portfolioTickers). Старые данные сохранены."
                )
            }
            database.withTransaction {
                // Replace only the tickers for which the provider returned matching
                // events. A partial feed must not wipe forecasts for other holdings.
                val refreshedTickers = matched.map { normalizeDividendTicker(it.ticker) }.toSet()
                refreshedTickers.forEach { ticker ->
                    dao.deleteUnreceivedLongShortDividendEventsForTicker(ticker)
                }
                matched.forEach { event ->
                    val ticker = normalizeDividendTicker(event.ticker)
                    val asset = byTicker[ticker] ?: return@forEach
                    val entitledQuantity = dividendEntitledQuantity(asset.quantity, event.recordDate, operationsByAssetId[asset.id].orEmpty())
                    if (entitledQuantity <= 0.0) return@forEach
                    val payout = PayoutEntity(
                        assetId = asset.id,
                        ticker = asset.ticker,
                        payoutType = "Дивиденд",
                        amountPerUnit = event.amountPerUnit,
                        quantity = entitledQuantity,
                        totalAmount = event.amountPerUnit * entitledQuantity,
                        taxAmount = 0.0,
                        expectedDate = event.paymentDate ?: event.recordDate,
                        actualDate = null,
                        status = event.status,
                        sourceKey = event.sourceKey,
                        recordDate = event.recordDate,
                        sourceName = "Long/Short"
                    )
                    val existing = dao.getPayoutBySourceKey(event.sourceKey)
                    if (existing == null) {
                        if (dao.insertPayout(payout) != -1L) importedDividends++
                    } else if (existing.status != "RECEIVED") {
                        dao.updatePayout(payout.copy(id = existing.id))
                        importedDividends++
                    }
                }
            }
        } catch (error: Exception) {
            transientFailures++
            val message = "Дивиденды: ${error.message ?: error.javaClass.simpleName}"
            errors += message
            setProgress(Data.Builder()
                .putString("summary", "Синхронизация выплат не завершена. $message Попытка ${runAttemptCount + 1} из 3.")
                .putInt("feed_events", feedEvents)
                .putInt("matched_dividends", matchedDividends)
                .build())
        }

        }

        // Build a separate, clearly labelled estimate from MOEX dividend history.
        // Only equity assets are eligible; funds, currencies and metals are not inferred.
        // Every portfolio share is eligible for history-based forecasting.
        // Do not maintain a hard-coded ticker allowlist: new and existing shares
        // must follow the same path. Non-equity instruments were excluded above
        // by isBondInstrument and are additionally gated here by the asset type.
        val classificationClient = CorporateEventsClient()
        val historyEquities = equities.filter { asset ->
            classificationClient.isEquityForDividendHistory(asset.ticker, asset.assetType)
        }
        val historyClient = MoexDividendHistoryClient()
        for ((index, asset) in historyEquities.withIndex()) {
            setProgress(Data.Builder()
                .putString("summary", "Прогнозы дивидендов: проверяю ${asset.ticker} (${index + 1} из ${historyEquities.size})…")
                .putInt("history_tickers_total", historyEquities.size)
                .putInt("history_tickers_processed", index)
                .putInt("history_forecasts", historyForecastsSaved)
                .build())
            try {
                val historyResult = historyClient.getHistory(asset.ticker)
                if (!historyResult.annualCoverageVerified) {
                    throw java.io.IOException(
                        "MOEX вернул неполную историю для ${asset.ticker}; прежний прогноз сохранён"
                    )
                }
                val history = historyResult.dividends
                if (history.isEmpty()) {
                    if (historyResult.allRelatedSecidsVerified) {
                        // Every current/legacy SECID was checked successfully and no
                        // dividend rows exist: this is a verified empty history.
                        database.withTransaction {
                            dao.deleteUnreceivedMyCapitalHistoryDividendForecastsForTicker(asset.ticker)
                        }
                        continue
                    }
                    throw java.io.IOException(
                        "поставщик истории дивидендов не вернул полную историю для ${asset.ticker}; прежний прогноз сохранён"
                    )
                }
                val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/Moscow"))
                val normalizedTicker = normalizeDividendTicker(asset.ticker)
                val confirmedFutureDates = providerDividendEvents.asSequence()
                    .filter { normalizeDividendTicker(it.ticker) == normalizedTicker }
                    .filter { it.status == "ANNOUNCED" || it.status == "RECOMMENDED" }
                    .mapNotNull { it.recordDate }
                    .map { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneOffset.UTC).toLocalDate() }
                    .filter { !it.isBefore(today) }
                    .distinct()
                    .toList()
                val assetOperations = dao.getOperationsForAsset(asset.id)
                val forecasts = calculateHistoricalDividendForecasts(
                    ticker = asset.ticker,
                    dividends = history,
                    today = today,
                    horizonMonths = 24,
                    futureAnchorDates = confirmedFutureDates
                ).let { forecasts ->
                    removeHistoryForecastsSupersededByProvider(
                        ticker = asset.ticker,
                        forecasts = forecasts,
                        events = providerDividendEvents
                    )
                }
                if (forecasts.isEmpty()) {
                    if (historyResult.allRelatedSecidsVerified) {
                        // Complete history has no repeatable annual/semiannual/
                        // quarterly schedule. Remove obsolete history-only estimates.
                        database.withTransaction {
                            dao.deleteUnreceivedMyCapitalHistoryDividendForecastsForTicker(asset.ticker)
                        }
                        continue
                    }
                    throw java.io.IOException(
                        "История дивидендов для ${asset.ticker} неполная; прежний прогноз сохранён"
                    )
                }

                database.withTransaction {
                    dao.deleteUnreceivedMyCapitalHistoryDividendForecastsForTicker(asset.ticker)
                    forecasts.forEach { forecast ->
                        val estimatedRecordDate = forecast.recordDate.atStartOfDay(java.time.ZoneOffset.UTC)
                            .toInstant().toEpochMilli()
                        val entitledQuantity = dividendEntitledQuantity(asset.quantity, estimatedRecordDate, assetOperations)
                        if (entitledQuantity <= 0.0) return@forEach
                        val payout = PayoutEntity(
                            assetId = asset.id,
                            ticker = asset.ticker,
                            payoutType = "Дивиденд",
                            amountPerUnit = forecast.amountPerShare,
                            quantity = entitledQuantity,
                            totalAmount = forecast.amountPerShare * entitledQuantity,
                            taxAmount = 0.0,
                            // Keep the historical estimate on the forecast timeline.
                            expectedDate = estimatedRecordDate,
                            actualDate = null,
                            status = "FORECAST",
                            sourceKey = forecast.sourceKey,
                            recordDate = estimatedRecordDate,
                            sourceName = "MyCapital · история дивидендов"
                        )
                        val existing = dao.getPayoutBySourceKey(forecast.sourceKey)
                        if (existing == null) {
                            if (dao.insertPayout(payout) != -1L) historyForecastsSaved++
                        } else if (existing.status != "RECEIVED") {
                            dao.updatePayout(payout.copy(id = existing.id))
                            historyForecastsSaved++
                        }
                    }
                }
            } catch (error: Exception) {
                // A failed ticker must trigger WorkManager retry. Previously this
                // error was only logged, so the worker could report SUCCESS while
                // the portfolio's history forecasts had never been refreshed.
                // Keep the last good forecast cache for this ticker.
                transientFailures++
                if (errors.size < 8) {
                    errors += "Прогноз ${asset.ticker}: история дивидендов не обновлена (${error.message ?: error.javaClass.simpleName})"
                }
            }
        }

        // Bond coupons remain sourced from MOEX ISS; the Long/Short feed is for equities.
        val bondAssets = assets.filter {
            isBondInstrument(it.ticker, it.name, it.assetType)
        }.distinctBy { it.ticker.uppercase() }
        val bondClient = CorporateEventsClient()
        var bondEventsReceived = 0
        var bondPayoutsSaved = 0
        var unsupportedBonds = 0
        for (asset in bondAssets) {
            try {
                // Normalize older imported positions that still carry the generic type "Другое".
                if (!asset.assetType.contains("облигац", ignoreCase = true)) {
                    dao.updateAsset(asset.copy(assetType = "Облигация"))
                }
                val events = bondClient.getEvents(asset.ticker, "Облигация")
                if (events.isEmpty()) {
                    throw java.io.IOException("MOEX ISS не вернул будущие купоны, амортизации или погашение для ${asset.ticker}; проверьте тикер и календарь MOEX.")
                }
                bondEventsReceived += events.size
                database.withTransaction {
                    events.forEach { event ->
                        val existing = dao.getPayoutBySourceKey(event.sourceKey)
                        if (existing == null) {
                            val inserted = dao.insertPayout(
                                PayoutEntity(
                                    assetId = asset.id,
                                    ticker = event.ticker,
                                    payoutType = event.type,
                                    amountPerUnit = event.amountPerUnit,
                                    quantity = asset.quantity,
                                    totalAmount = event.amountPerUnit * asset.quantity,
                                    taxAmount = 0.0,
                                    expectedDate = event.eventDate,
                                    actualDate = null,
                                    status = "ANNOUNCED",
                                    sourceKey = event.sourceKey,
                                    sourceName = "MOEX ISS"
                                )
                            )
                            if (inserted != -1L) bondPayoutsSaved++
                        } else if (existing.status == "EXPECTED" || existing.status == "ANNOUNCED") {
                            dao.updatePayout(existing.copy(
                                assetId = asset.id,
                                amountPerUnit = event.amountPerUnit,
                                quantity = asset.quantity,
                                totalAmount = event.amountPerUnit * asset.quantity,
                                expectedDate = event.eventDate,
                                status = "ANNOUNCED",
                                sourceName = "MOEX ISS"
                            ))
                            bondPayoutsSaved++
                        }
                    }
                }
            } catch (_: UnsupportedCorporateEventsInstrumentException) {
                unsupportedBonds++
            } catch (error: Exception) {
                transientFailures++
                if (errors.size < 8) errors += "Купоны ${asset.ticker}: ${error.message ?: error.javaClass.simpleName}"
            }
        }

        // Reconcile legacy and cross-provider rows after refreshing all dividend sources.
        database.withTransaction {
            duplicateUnreceivedDividendPayoutIds(dao.getAllPayoutsForSync())
                .forEach { dao.deleteUnreceivedPayoutById(it) }
        }

        val summary = buildString {
            append("Акции: получено событий $feedEvents, совпадений $matchedDividends, записей $importedDividends; прогнозов по истории дивидендов добавлено/обновлено $historyForecastsSaved. ")
            append("Облигации: найдено ${bondAssets.size}, получено будущих событий выплат (купоны, амортизации, погашения) $bondEventsReceived, записей добавлено/обновлено $bondPayoutsSaved, неподдерживаемых $unsupportedBonds.")
            if (errors.isNotEmpty()) append(" Ошибки: ").append(errors.joinToString("; "))
        }
        val output = Data.Builder()
            .putString("summary", summary)
            .putInt("feed_events", feedEvents)
            .putInt("matched_dividends", matchedDividends)
            .putInt("imported_dividends", importedDividends)
            .putInt("history_forecasts", historyForecastsSaved)
            .putInt("bond_assets", bondAssets.size)
            .putInt("bond_events", bondEventsReceived)
            .putInt("bond_payouts_saved", bondPayoutsSaved)
            .build()

        setProgress(Data.Builder()
            .putString("summary", summary)
            .putInt("feed_events", feedEvents)
            .putInt("matched_dividends", matchedDividends)
            .putInt("imported_dividends", importedDividends)
            .putInt("bond_assets", bondAssets.size)
            .putInt("bond_events", bondEventsReceived)
            .putInt("bond_payouts_saved", bondPayoutsSaved)
            .build())
        if (transientFailures > 0 && runAttemptCount < 2) Result.retry()
        else if (transientFailures > 0) Result.failure(output)
        else Result.success(output)
    }
}
