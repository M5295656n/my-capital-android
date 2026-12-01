package ru.mycapital.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AssetIdentityTest {
    private fun asset(id: Long, ticker: String) = AssetEntity(
        id = id,
        ticker = ticker,
        name = ticker,
        assetType = "Акция",
        quantity = 1.0,
        averagePrice = 10.0,
        currentPrice = 10.0
    )

    @Test
    fun tickerLookupIsCaseInsensitiveAndWhitespaceInsensitive() {
        val expected = asset(1, "SBER")
        assertSame(expected, findUniqueAssetByTicker(listOf(expected), " sber "))
    }

    @Test
    fun tickerLookupRejectsAmbiguousDuplicates() {
        val assets = listOf(asset(1, "SBER"), asset(2, " sber "))
        assertTrue(findUniqueAssetByTicker(assets, "SBER") == null)
    }

    @Test
    fun exactAssetIdWinsEvenWhenTickerIsDuplicated() {
        val first = asset(1, "SBER")
        val second = asset(2, "SBER")
        val assets = listOf(first, second)

        assertTrue(belongsToAsset(second, assets, rowAssetId = 2, rowTicker = "SBER"))
        assertFalse(belongsToAsset(first, assets, rowAssetId = 2, rowTicker = "SBER"))
    }

    @Test
    fun tickerFallbackIsAllowedOnlyForUniqueAssetAndMissingOrDeletedId() {
        val only = asset(1, "SBER")
        assertTrue(belongsToAsset(only, listOf(only), rowAssetId = null, rowTicker = "sber"))
        assertTrue(belongsToAsset(only, listOf(only), rowAssetId = 99, rowTicker = "sber"))

        val duplicate = asset(2, "SBER")
        assertFalse(belongsToAsset(only, listOf(only, duplicate), rowAssetId = null, rowTicker = "SBER"))
        assertFalse(belongsToAsset(only, listOf(only, duplicate), rowAssetId = 99, rowTicker = "SBER"))
    }

    @Test
    fun existingDifferentAssetIdNeverFallsBackToTicker() {
        val first = asset(1, "SBER")
        val second = asset(2, "GAZP")
        assertFalse(belongsToAsset(first, listOf(first, second), rowAssetId = 2, rowTicker = "SBER"))
    }
}
