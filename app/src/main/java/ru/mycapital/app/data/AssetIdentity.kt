package ru.mycapital.app.data

import java.util.Locale

/** Normalize instrument symbols consistently before matching persisted asset identities. */
internal fun normalizeAssetTicker(ticker: String?): String =
    ticker?.trim()?.uppercase(Locale.ROOT).orEmpty()

/** A ticker-only lookup is safe only when exactly one asset owns that normalized ticker. */
internal fun findUniqueAssetByTicker(
    assets: List<AssetEntity>,
    ticker: String?
): AssetEntity? {
    val normalized = normalizeAssetTicker(ticker)
    if (normalized.isBlank()) return null
    val matches = assets.filter { normalizeAssetTicker(it.ticker) == normalized }
    return matches.singleOrNull()
}

/**
 * Match a historical row to an asset without crossing identities.
 * A live assetId is authoritative. Ticker fallback is allowed only for a missing
 * or dangling assetId and only when the ticker is unique in the current asset set.
 */
internal fun belongsToAsset(
    asset: AssetEntity,
    allAssets: List<AssetEntity>,
    rowAssetId: Long?,
    rowTicker: String?
): Boolean {
    if (rowAssetId != null && allAssets.any { it.id == rowAssetId }) {
        return rowAssetId == asset.id
    }
    val unique = findUniqueAssetByTicker(allAssets, rowTicker) ?: return false
    return unique.id == asset.id
}
