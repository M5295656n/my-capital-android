package ru.mycapital.app

import ru.mycapital.app.data.OperationEntity

internal const val ALL_HISTORY_ACCOUNTS = "ALL"
internal const val UNASSIGNED_HISTORY_ACCOUNT = "UNASSIGNED"

internal fun historyAccountId(operation: OperationEntity): String? =
    operation.accountId?.takeIf { it.isNotBlank() } ?: historyAccountId(operation.sourceKey)

internal fun historyAccountId(sourceKey: String?): String? {
    if (sourceKey.isNullOrBlank() || !sourceKey.startsWith("SBER:")) return null
    val parts = sourceKey.split(':', limit = 3)
    if (parts.size < 3) return null

    // Legacy imports used SBER:TRADE:... / SBER:CASH:... without an
    // account identifier. New imports use SBER:<accountId>:TRADE|CASH|PAYOUT:...
    // Do not mistake a legacy source category for a broker account ID.
    val secondSegment = parts[1]
    if (secondSegment.uppercase() in setOf("TRADE", "CASH", "PAYOUT")) return null
    return secondSegment.takeIf { it.isNotBlank() }
}

/**
 * Stable FIFO namespace for every trade origin. Legacy broker imports that predate
 * account-scoped keys stay isolated from manually entered trades; their account
 * remains unknown and is never guessed from ticker or date.
 */
internal fun fifoTradeBookId(operation: OperationEntity): String {
    val sourceKey = operation.sourceKey?.takeIf { it.isNotBlank() }
    // A legacy Sber key has no reliable agreement ID, even if a later migration
    // populated accountId. Keep it in the legacy-import book rather than guessing.
    if (sourceKey?.startsWith("SBER:", ignoreCase = true) == true) {
        return brokerAccountIdFromTradeSourceKey(sourceKey)?.let { "ACCOUNT:$it" }
            ?: "LEGACY_IMPORTED"
    }
    // An account ID alone does not prove broker provenance: a manual trade must
    // never join imported FIFO lots merely because it carries account metadata.
    return if (sourceKey != null && !operation.accountId.isNullOrBlank()) {
        "ACCOUNT:${operation.accountId}"
    } else {
        "MANUAL"
    }
}
