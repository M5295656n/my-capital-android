package ru.mycapital.app.data

import java.time.LocalDate
import org.junit.Assert.assertEquals
import java.time.ZoneId
import org.junit.Test

class MoexDividendHistoryClientTest {
    @Test
    fun sberFiveYearGrowthUsesLatestCompletedFiveYearPeriod() {
        val rows = listOf(
            dividend("2020-05-12", 18.70),
            // Sber paid no dividend in 2022; no event row is expected for that year.
            dividend("2022-05-11", 25.00),
            dividend("2023-07-11", 33.30),
            dividend("2024-07-18", 34.84),
            dividend("2025-07-20", 37.64)
        )

        val metrics = calculateDividendHistoryMetrics(
            rows,
            currentPrice = 292.43,
            today = LocalDate.of(2026, 11, 6),
            annualCoverageVerified = false
        )

        assertEquals((Math.pow(37.64 / 18.70, 1.0 / 5.0) - 1.0) * 100.0, metrics.fiveYearGrowthPercent!!, 0.01)
    }

    @Test
    fun currentPartialYearIsExcludedFromFiveYearGrowth() {
        val rows = listOf(
            dividend("2020-07-12", 10.0),
            dividend("2025-07-18", 20.0),
            dividend("2026-07-18", 100.0)
        )
        val metrics = calculateDividendHistoryMetrics(
            rows, 100.0, LocalDate.of(2026, 11, 6), annualCoverageVerified = false
        )
        assertEquals((Math.pow(2.0, 1.0 / 5.0) - 1.0) * 100.0, metrics.fiveYearGrowthPercent!!, 0.001)
    }

    @Test
    fun forwardYieldUsesDeclaredAndForecastPaymentsInNext365Days() {
        val today = LocalDate.of(2026, 11, 6)
        fun millis(date: String) = LocalDate.parse(date).atStartOfDay(ZoneId.of("Europe/Moscow"))
            .toInstant().toEpochMilli()
        val events = listOf(
            DividendCalendarEvent("SBER", 18.70, "FORECAST", millis("2027-05-10"), null, "forecast-2027"),
            DividendCalendarEvent("SBER", 5.00, "ANNOUNCED", millis("2027-08-10"), null, "announced-2027"),
            DividendCalendarEvent("GAZP", 20.00, "FORECAST", millis("2027-05-10"), null, "gazp-2027"),
            DividendCalendarEvent("SBER", 99.00, "FORECAST", millis("2028-01-10"), null, "outside-window")
        )

        val yield = calculateForwardDividendYieldPercent(events, "SBER", 292.43, today)

        assertEquals((23.70 / 292.43) * 100.0, yield!!, 0.001)
    }

    @Test
    fun forwardYieldPrefersCashPaymentDateOverRegistryDate() {
        val events = listOf(
            DividendCalendarEvent(
                ticker = "SBER",
                amountPerUnit = 25.0,
                status = "ANNOUNCED",
                recordDate = LocalDate.of(2027, 11, 1).atStartOfDay(ZoneId.of("Europe/Moscow")).toInstant().toEpochMilli(),
                paymentDate = LocalDate.of(2026, 12, 1).atStartOfDay(ZoneId.of("Europe/Moscow")).toInstant().toEpochMilli(),
                sourceKey = "SBER:cash-date"
            )
        )

        val yield = calculateForwardDividendYieldPercent(
            events = events,
            ticker = "SBER",
            currentPrice = 250.0,
            today = LocalDate.of(2026, 11, 14)
        )

        assertEquals(10.0, yield!!, 0.000001)
    }

    @Test
    fun forecastsRecurringDividendMonthFromRecentHistoryUsingMedianAmountAndDate() {
        val history = listOf(
            dividend("2023-05-18", 4.0),
            dividend("2024-05-22", 5.0),
            dividend("2025-05-20", 4.8),
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12
        )

        assertEquals(1, forecasts.size)
        assertEquals("T", forecasts.single().ticker)
        assertEquals(4.8, forecasts.single().amountPerShare, 0.000001)
        assertEquals(LocalDate.of(2027, 5, 24), forecasts.single().recordDate)
        assertEquals("MYCAPITAL_HISTORY:T:2027-05-24", forecasts.single().sourceKey)
    }

    @Test
    fun forecastsCurrentTickerUsingHistoricalRowsFromPreviousTickerAlias() {
        val legacyHistory = listOf(
            dividend("2025-05-16", 3.2).copy(secid = "TCSG"),
            dividend("2026-05-25", 4.5).copy(secid = "T")
        )
        val normalizedHistory = legacyHistory.map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = normalizedHistory,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12
        )

        assertEquals(1, forecasts.size)
        assertEquals(LocalDate.of(2027, 6, 3), forecasts.single().recordDate)
        assertEquals(3.85, forecasts.single().amountPerShare, 0.000001)
    }

    @Test
    fun adjustsPreSplitDividendAmountsToCurrentShareUnitsBeforeForecasting() {
        val history = listOf(
            dividend("2025-05-16", 32.0).copy(secid = "T"),
            dividend("2026-05-25", 4.5).copy(secid = "T")
        )
        val splits = listOf(
            HistoricalSplit(
                secid = "T",
                tradedate = LocalDate.of(2026, 4, 17),
                before = 1.0,
                after = 10.0
            )
        )

        val adjusted = adjustHistoricalDividendsForSplits(history, splits)
        assertEquals(3.2, adjusted[0].amountPerShare, 0.000001)
        assertEquals(4.5, adjusted[1].amountPerShare, 0.000001)

        val forecast = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = adjusted,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12
        ).single()
        assertEquals(LocalDate.of(2027, 6, 3), forecast.recordDate)
        assertEquals(3.85, forecast.amountPerShare, 0.000001)
    }

    @Test
    fun ignoresOldAndNonRubleHistoryWhenEstimatingRecurringPayments() {
        val history = listOf(
            dividend("2020-05-20", 100.0).copy(secid = "T"),
            dividend("2023-05-20", 4.0).copy(secid = "T"),
            dividend("2024-05-20", 5.0).copy(secid = "T"),
            dividend("2025-05-20", 100.0).copy(secid = "T", currency = "USD")
        )

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12
        )

        assertEquals(1, forecasts.size)
        assertEquals(4.5, forecasts.single().amountPerShare, 0.000001)
    }

    @Test
    fun forecastsX5NextJulyDividendFromItsTwoRecentJulyPayments() {
        val history = listOf(
            dividend("2025-07-09", 648.0),
            dividend("2026-07-07", 245.0)
        ).map { it.copy(secid = "X5") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "X5",
            dividends = history,
            today = LocalDate.of(2026, 11, 14)
        )

        assertEquals(true, forecasts.any { it.recordDate == LocalDate.of(2027, 7, 5) })
        assertEquals(446.5, forecasts.first { it.recordDate == LocalDate.of(2027, 7, 5) }.amountPerShare, 0.000001)
    }

    @Test
    fun forecastsQuarterlyPayoutsFromRecentCadenceAndUpcomingConfirmedAnchor() {
        val history = listOf(
            dividend("2026-01-20", 4.5),
            dividend("2026-04-20", 4.6),
            dividend("2026-07-20", 4.7),
            dividend("2026-10-20", 4.8)
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12,
            futureAnchorDates = listOf(LocalDate.of(2026, 12, 14))
        )

        assertEquals(3, forecasts.size)
        assertEquals(LocalDate.of(2027, 3, 15), forecasts[0].recordDate)
        assertEquals(LocalDate.of(2027, 6, 14), forecasts[1].recordDate)
        assertEquals(LocalDate.of(2027, 9, 13), forecasts[2].recordDate)
        assertEquals(4.7, forecasts[0].amountPerShare, 0.000001)
    }

    @Test
    fun forecastsFourQuarterlyPaymentsAcrossTheNextYear() {
        val history = listOf(
            dividend("2026-01-20", 4.5),
            dividend("2026-04-20", 4.6),
            dividend("2026-07-20", 4.7),
            dividend("2026-10-20", 4.8)
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12
        )

        assertEquals(4, forecasts.size)
        assertEquals(
            listOf(1, 4, 7, 10),
            forecasts.map { it.recordDate.monthValue }
        )
        assertEquals(
            listOf(
                LocalDate.of(2027, 1, 19),
                LocalDate.of(2027, 4, 20),
                LocalDate.of(2027, 7, 20),
                LocalDate.of(2027, 10, 19)
            ),
            forecasts.map { it.recordDate }
        )
    }

    @Test
    fun quarterlyCadenceIgnoresOneLongSkippedPeriod() {
        val history = listOf(
            dividend("2025-05-10", 10.0),
            dividend("2025-08-10", 11.0),
            dividend("2025-11-10", 12.0),
            dividend("2026-02-10", 13.0),
            // One delayed/missed distribution must not turn the whole series annual.
            dividend("2026-10-10", 14.0)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "TATN",
            dividends = history,
            today = LocalDate.of(2026, 11, 1),
            horizonMonths = 12
        )

        assertEquals(4, forecasts.size)
        assertEquals(listOf(1, 4, 7, 10), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun frequentIssuerCadenceProducesThreeOrFourAnnualEstimates() {
        val history = listOf(
            dividend("2025-06-01", 0.25),
            dividend("2025-09-01", 0.26),
            dividend("2025-12-01", 0.27),
            dividend("2026-03-01", 0.28),
            dividend("2026-06-01", 0.29),
            dividend("2026-09-01", 0.30)
        ).map { it.copy(secid = "OZPH") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "OZPH",
            dividends = history,
            today = LocalDate.of(2026, 10, 1),
            horizonMonths = 12
        )

        assertEquals(4, forecasts.size)
    }

    @Test
    fun doesNotForecastMultipleDividendEventsFromTheSameMonth() {
        val history = listOf(
            dividend("2024-05-10", 1.0),
            dividend("2024-05-25", 2.0),
            dividend("2025-05-12", 1.2),
            dividend("2025-05-27", 2.2)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "TATN",
            dividends = history,
            today = LocalDate.of(2026, 1, 1),
            horizonMonths = 12
        )

        assertEquals(0, forecasts.size)
    }

    @Test
    fun rejectsMonthlyPaymentPatternInsteadOfForecastingAdjacentMonths() {
        val history = (0..11).map { index ->
            dividend("2025-${(index + 1).toString().padStart(2, '0')}-15", 1.0 + index)
                .copy(secid = "T")
        }
        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 1, 1),
            horizonMonths = 12
        )
        assertEquals(0, forecasts.size)
    }

    @Test
    fun forecastsAnnualDividendWhenRecordMonthDriftsBetweenYears() {
        val history = listOf(
            dividend("2024-04-15", 3.0),
            dividend("2025-06-15", 4.0),
            dividend("2026-08-15", 5.0)
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 9, 1),
            horizonMonths = 18
        )

        assertEquals(1, forecasts.size)
        assertEquals(LocalDate.of(2027, 10, 15), forecasts.single().recordDate)
        assertEquals(4.0, forecasts.single().amountPerShare, 0.000001)
    }

    @Test
    fun forecastsSemiannualPaymentsForBothPeriodsIn2027() {
        val history = listOf(
            dividend("2025-04-15", 3.0),
            dividend("2025-10-15", 3.2),
            dividend("2026-04-15", 3.4),
            dividend("2026-10-15", 3.6)
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 1),
            horizonMonths = 12
        )

        assertEquals(2, forecasts.size)
        assertEquals(listOf(4, 10), forecasts.map { it.recordDate.monthValue })
        assertEquals(3.4, forecasts[0].amountPerShare, 0.000001)
        assertEquals(3.4, forecasts[1].amountPerShare, 0.000001)
    }

    @Test
    fun mergesMonthRecurrenceAndCadenceWithoutDuplicatingSamePayment() {
        val history = listOf(
            dividend("2025-04-15", 3.0),
            dividend("2025-10-15", 3.2),
            dividend("2026-04-15", 3.4),
            dividend("2026-10-15", 3.6)
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 1),
            horizonMonths = 12
        )

        assertEquals(2, forecasts.size)
    }

    @Test
    fun doesNotForecastIrregularOneOffPaymentsWithoutRecurringCadence() {
        val history = listOf(
            dividend("2024-02-15", 12.0),
            dividend("2025-09-20", 18.0),
            dividend("2026-11-02", 25.0)
        ).map { it.copy(secid = "T") }

        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = history,
            today = LocalDate.of(2026, 11, 14),
            horizonMonths = 12
        )

        assertEquals(0, forecasts.size)
    }

    @Test
    fun doesNotForecastMonthWithOnlyOneHistoricalOccurrence() {
        val forecasts = calculateHistoricalDividendForecasts(
            ticker = "T",
            dividends = listOf(dividend("2025-05-20", 4.8).copy(secid = "T")),
            today = LocalDate.of(2026, 11, 14)
        )

        assertEquals(0, forecasts.size)
    }

    @Test
    fun historyForecastYieldUsesStoredForecastAndDeclaredPayouts() {
        val today = LocalDate.of(2026, 11, 14)
        fun millis(date: String) = LocalDate.parse(date).atStartOfDay(ZoneId.of("Europe/Moscow"))
            .toInstant().toEpochMilli()
        val payouts = listOf(
            PayoutEntity(assetId = null, ticker = "T", payoutType = "Дивиденд", amountPerUnit = 4.8, quantity = 4.0,
                totalAmount = 19.2, expectedDate = millis("2027-05-20"), recordDate = millis("2027-05-20"),
                status = "FORECAST", sourceKey = "MYCAPITAL_HISTORY:T:2027-05-20"),
            PayoutEntity(assetId = null, ticker = "T", payoutType = "Дивиденд", amountPerUnit = 2.0, quantity = 4.0,
                totalAmount = 8.0, expectedDate = millis("2027-08-20"), status = "ANNOUNCED",
                sourceKey = "ANNOUNCED:T:2027-08-20"),
            PayoutEntity(assetId = null, ticker = "SBER", payoutType = "Дивиденд", amountPerUnit = 100.0, quantity = 1.0,
                totalAmount = 100.0, expectedDate = millis("2027-05-20"), status = "FORECAST")
        )

        val yield = calculateForwardDividendYieldPercentFromPayouts(payouts, "T", 300.0, today)

        assertEquals((4.8 + 2.0) / 300.0 * 100.0, yield!!, 0.000001)
    }

    @Test
    fun forecastsTwoIndependentAnnualDividendPeriods() {
        val history = listOf(
            dividend("2024-04-15", 3.0), dividend("2025-04-17", 3.2),
            dividend("2024-10-15", 4.0), dividend("2025-10-17", 4.2)
        ).map { it.copy(secid = "T") }
        val forecasts = calculateHistoricalDividendForecasts(
            "T", history, LocalDate.of(2026, 1, 1), horizonMonths = 12
        )
        assertEquals(2, forecasts.size)
        assertEquals(listOf(4, 10), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun forecastsThreeIndependentAnnualDividendPeriods() {
        val history = listOf(
            dividend("2024-03-10", 2.0), dividend("2025-03-12", 2.2),
            dividend("2024-07-10", 3.0), dividend("2025-07-12", 3.2),
            dividend("2024-11-10", 4.0), dividend("2025-11-12", 4.2)
        ).map { it.copy(secid = "T") }
        val forecasts = calculateHistoricalDividendForecasts(
            "T", history, LocalDate.of(2026, 1, 1), horizonMonths = 12
        )
        assertEquals(3, forecasts.size)
        assertEquals(listOf(3, 7, 11), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun forecastsThreePaymentsPerYearFromFourMonthCadence() {
        val history = listOf(
            dividend("2025-02-01", 1.0),
            dividend("2025-06-01", 1.1),
            dividend("2025-10-01", 1.2),
            dividend("2026-02-01", 1.3),
            dividend("2026-06-01", 1.4),
            dividend("2026-10-01", 1.5)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            "TATN", history, LocalDate.of(2026, 11, 1), horizonMonths = 12
        )

        assertEquals(3, forecasts.size)
        assertEquals(listOf(1, 6, 10), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun forecastsEachIndependentAnnualDividendSlotWithoutCollapsingThem() {
        val history = listOf(
            dividend("2024-03-10", 2.0), dividend("2025-03-12", 2.2),
            dividend("2024-07-10", 3.0), dividend("2025-07-12", 3.2),
            dividend("2024-11-10", 4.0), dividend("2025-11-12", 4.2)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            "TATN", history, LocalDate.of(2026, 1, 1), horizonMonths = 12
        )

        assertEquals(3, forecasts.size)
        assertEquals(listOf(3, 7, 11), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun parsesCompleteDohodHistoryAndExcludesItsForecastRows() {
        val index = """{"updatedAt":"2026-11-27T05:00:00Z","tickers":["TATN"]}"""
        val history = """{
            "ticker":"TATN","scrapedAt":"2026-11-27T05:00:00Z",
            "payments":[
                {"recordDate":"2026-10-13","amount":32.88,"isForecast":false},
                {"recordDate":"2026-07-15","amount":11.61,"isForecast":false},
                {"recordDate":"2027-01-10","amount":31.44,"isForecast":true},
                {"recordDate":"2027-07-15","amount":0,"isForecast":true}
            ]
        }"""
        val rows = parseDohodHistoricalDividends("TATN", index, history, LocalDate.of(2026, 11, 27))
        assertEquals(2, rows.size)
        assertEquals(listOf(LocalDate.of(2026, 7, 15), LocalDate.of(2026, 10, 13)), rows.map { it.recordDate })
        assertEquals(listOf(11.61, 32.88), rows.map { it.amountPerShare })
    }

    @Test
    fun parsesSmartlabPaidHistoryAsFallbackAndIgnoresRecommendationsAndForeignCurrency() {
        val index = """{"updatedAt":"2026-11-27T05:00:00Z","tickers":["T"]}"""
        val history = """{
            "ticker":"T","scrapedAt":"2026-11-27T05:00:00Z",
            "payments":[
                {"recordDate":"2026-10-12","amount":4.7,"currency":"RUB","status":"paid"},
                {"recordDate":"2026-12-14","amount":4.8,"currency":"RUB","status":"recommended"},
                {"recordDate":"2025-10-06","amount":2.0,"currency":"USD","status":"paid"}
            ]
        }"""
        val rows = parseSmartlabHistoricalDividends("T", index, history, LocalDate.of(2026, 11, 27))
        assertEquals(1, rows.size)
        assertEquals(LocalDate.of(2026, 10, 12), rows.single().recordDate)
        assertEquals(4.7, rows.single().amountPerShare, 0.000001)
    }

    @Test
    fun rejectsUnlistedTickerAndStaleDividendDataset() {
        val index = """{"updatedAt":"2026-11-27T05:00:00Z","tickers":["SBER"]}"""
        val freshHistory = """{"ticker":"T","scrapedAt":"2026-11-27T05:00:00Z","payments":[{"recordDate":"2026-10-01","amount":1.0,"isForecast":false}]}"""
        val staleHistory = """{"ticker":"SBER","scrapedAt":"2026-09-01T05:00:00Z","payments":[{"recordDate":"2026-10-01","amount":1.0,"isForecast":false}]}"""
        assertEquals(0, parseDohodHistoricalDividends("T", index, freshHistory, LocalDate.of(2026, 11, 27)).size)
        assertEquals(0, parseDohodHistoricalDividends("SBER", index, staleHistory, LocalDate.of(2026, 11, 27)).size)
    }

    @Test
    fun tatneftThreeRecurringAnnualSlotsDoNotBecomeFourQuarterlyForecasts() {
        val history = listOf(
            dividend("2023-07-11", 27.71), dividend("2023-10-11", 27.54),
            dividend("2024-01-09", 35.17), dividend("2024-07-09", 25.17),
            dividend("2024-10-08", 38.20), dividend("2025-01-08", 17.39),
            dividend("2025-06-02", 43.11), dividend("2025-10-14", 14.35),
            dividend("2026-01-11", 8.13), dividend("2026-07-15", 11.61),
            dividend("2026-10-13", 32.88)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            "TATN", history, LocalDate.of(2026, 11, 27), horizonMonths = 12
        )

        assertEquals(3, forecasts.size)
        assertEquals(listOf(1, 7, 10), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun tatneftThreeAnnualSlotsRemainThreePerYearAcrossTheWorkersTwentyFourMonthHorizon() {
        val history = listOf(
            dividend("2023-07-11", 27.71), dividend("2023-10-11", 27.54),
            dividend("2024-01-09", 35.17), dividend("2024-07-09", 25.17),
            dividend("2024-10-08", 38.20), dividend("2025-01-08", 17.39),
            dividend("2025-06-02", 43.11), dividend("2025-10-14", 14.35),
            dividend("2026-01-11", 8.13), dividend("2026-07-15", 11.61),
            dividend("2026-10-13", 32.88)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            "TATN", history, LocalDate.of(2026, 11, 27), horizonMonths = 24
        )

        assertEquals(6, forecasts.size)
        assertEquals(
            listOf(1, 7, 10, 1, 7, 10),
            forecasts.map { it.recordDate.monthValue }
        )
        assertEquals(
            listOf(2027, 2027, 2027, 2028, 2028, 2028),
            forecasts.map { it.recordDate.year }
        )
    }

    @Test
    fun twoAnnualDividendSlotsWinOverNoisyThreePerYearIntervalVoteAcrossTwentyFourMonths() {
        val history = listOf(
            dividend("2024-03-10", 2.0),
            dividend("2024-11-10", 4.0),
            dividend("2025-03-10", 2.2),
            dividend("2025-11-10", 4.2),
            dividend("2026-03-10", 2.4),
            dividend("2026-11-10", 4.4)
        ).map { it.copy(secid = "YDEX") }

        val forecasts = calculateHistoricalDividendForecasts(
            "YDEX", history, LocalDate.of(2026, 11, 27), horizonMonths = 24
        )

        assertEquals(4, forecasts.size)
        assertEquals(
            listOf(
                LocalDate.of(2027, 3, 10),
                LocalDate.of(2027, 11, 10),
                LocalDate.of(2028, 3, 10),
                LocalDate.of(2028, 11, 10)
            ),
            forecasts.map { it.recordDate }
        )
    }

    @Test
    fun yandexRealAprilAndSeptemberPaymentSlotsDoNotBecomeThreeSemiannualCadenceForecasts() {
        // Paid-history rows from the public issuer datasets:
        // two recurring annual slots (April and September), with the gaps
        // alternating around 147/210 days. Interval voting incorrectly picks
        // a semiannual cadence and invents additional payments.
        val history = listOf(
            dividend("2024-09-20", 80.0),
            dividend("2025-04-28", 80.0),
            dividend("2025-09-29", 80.0),
            dividend("2026-04-27", 110.0),
            dividend("2026-09-21", 110.0)
        ).map { it.copy(secid = "YDEX") }

        val forecasts = calculateHistoricalDividendForecasts(
            "YDEX", history, LocalDate.of(2026, 11, 27), horizonMonths = 24
        )

        assertEquals(4, forecasts.size)
        assertEquals(
            listOf(
                LocalDate.of(2027, 4, 27),
                LocalDate.of(2027, 9, 21),
                LocalDate.of(2028, 4, 27),
                LocalDate.of(2028, 9, 21)
            ),
            forecasts.map { it.recordDate }
        )
    }

    @Test
    fun motherAndChildShiftingSemiannualPaymentsDoNotBecomeQuarterlyForecasts() {
        // Real paid-history pattern: 2024 had three exceptional distributions,
        // while the latest two calendar years each had two; dates drifted from
        // May/October to July/October, producing misleading short intervals.
        val history = listOf(
            dividend("2024-06-20", 141.0),
            dividend("2024-09-09", 22.0),
            dividend("2024-11-29", 20.0),
            dividend("2025-05-19", 22.0),
            dividend("2025-10-20", 42.0),
            dividend("2026-07-14", 47.0),
            dividend("2026-10-19", 38.0)
        ).map { it.copy(secid = "MDMG") }

        val forecasts = calculateHistoricalDividendForecasts(
            "MDMG", history, LocalDate.of(2026, 11, 27), horizonMonths = 24
        )

        assertEquals(4, forecasts.size)
        assertEquals(
            listOf(
                LocalDate.of(2027, 7, 14),
                LocalDate.of(2027, 10, 19),
                LocalDate.of(2028, 7, 14),
                LocalDate.of(2028, 10, 19)
            ),
            forecasts.map { it.recordDate }
        )
        assertEquals(listOf(34.5, 40.0, 34.5, 40.0), forecasts.map { it.amountPerShare })
    }

    @Test
    fun annualPayerGetsOneForecastInEachFutureCalendarYear() {
        val history = listOf(
            dividend("2024-05-15", 10.0),
            dividend("2025-05-16", 11.0),
            dividend("2026-05-15", 12.0)
        ).map { it.copy(secid = "SBER") }

        val forecasts = calculateHistoricalDividendForecasts(
            "SBER", history, LocalDate.of(2026, 11, 27), horizonMonths = 24
        )

        assertEquals(2, forecasts.size)
        assertEquals(listOf(2027, 2028), forecasts.map { it.recordDate.year })
        assertEquals(listOf(5, 5), forecasts.map { it.recordDate.monthValue })
    }

    @Test
    fun annualSlotAdvancesOneCalendarYearAfterAMissedYear() {
        val history = listOf(
            dividend("2023-07-11", 27.71),
            dividend("2024-07-09", 25.17),
            dividend("2026-07-15", 11.61)
        ).map { it.copy(secid = "TATN") }

        val forecasts = calculateHistoricalDividendForecasts(
            "TATN", history, LocalDate.of(2026, 11, 27), horizonMonths = 14
        )

        assertEquals(listOf(LocalDate.of(2027, 7, 15)), forecasts.map { it.recordDate })
    }

    @Test
    fun rejectsHistoryFileWhoseTickerDoesNotMatchRequestedTicker() {
        val index = """{"updatedAt":"2026-11-27T05:00:00Z","tickers":["TATN"]}"""
        val wrongIssuer = """{"ticker":"TATNP","scrapedAt":"2026-11-27T05:00:00Z","payments":[{"recordDate":"2026-10-13","amount":32.88,"isForecast":false}]}"""

        assertEquals(
            0,
            parseDohodHistoricalDividends("TATN", index, wrongIssuer, LocalDate.of(2026, 11, 27)).size
        )
    }

    private fun dividend(date: String, amount: Double) =
        HistoricalDividend("SBER", LocalDate.parse(date), amount, "RUB")
    @Test
    fun adjacentMonthLukoilHistoryForecastsWithin45DaysCollapseToOneEstimate() {
        val forecasts = listOf(
            HistoricalDividendForecast("LKOH", 550.0, LocalDate.parse("2027-05-20"), "lkoh-may"),
            HistoricalDividendForecast("LKOH", 489.50, LocalDate.parse("2027-06-18"), "lkoh-june")
        )
        val result = reconcileAdjacentMonthDividendForecasts(forecasts)
        assertEquals(1, result.size)
        assertEquals("lkoh-june", result.single().sourceKey)
    }

    @Test
    fun separateQuarterlyDividendForecastsMoreThan45DaysApartRemainSeparate() {
        val forecasts = listOf(
            HistoricalDividendForecast("LKOH", 200.0, LocalDate.parse("2027-03-01"), "lkoh-q1"),
            HistoricalDividendForecast("LKOH", 210.0, LocalDate.parse("2027-06-01"), "lkoh-q2")
        )
        assertEquals(2, reconcileAdjacentMonthDividendForecasts(forecasts).size)
    }

}
