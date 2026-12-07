package ru.mycapital.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal data class SyncSnapshotEnvelope(
    val schemaVersion: Int,
    val appVersion: String,
    val capturedAt: Long,
    val payloadJson: String,
    val sha256: String,
    val payloadBytes: Int
)

/**
 * Builds an explicit allow-listed export. Never serialize Room entities directly:
 * their local IDs, broker account IDs, source keys and user notes must stay on-device.
 */
internal object PortfolioSyncSnapshotBuilder {
    private const val SCHEMA_VERSION = 1
    private const val MAX_PAYLOAD_BYTES = 1_048_576
    private const val MAX_OPERATIONS = 5_000
    private const val MAX_PAYOUTS = 2_000
    private const val MAX_HISTORY_POINTS = 5_000

    suspend fun build(
        dao: PortfolioDao,
        appVersion: String,
        capturedAt: Long = System.currentTimeMillis()
    ): SyncSnapshotEnvelope {
        require(appVersion.isNotBlank() && appVersion.length <= 32) {
            "Некорректная версия приложения."
        }

        val assets = dao.getAssets().sortedBy { it.ticker.uppercase() }
        val operations = dao.getAllOperationsForSync()
        val payouts = dao.getAllPayoutsForSync()
        val history = dao.getAllPortfolioSnapshotsForSync()
        val cash = dao.getCashBalance() ?: 0.0

        require(cash.isFinite() && cash >= 0.0) { "Некорректный остаток денежных средств." }
        assets.forEach {
            require(
                it.quantity.isFinite() && it.quantity >= 0.0 &&
                    it.averagePrice.isFinite() && it.averagePrice >= 0.0 &&
                    it.currentPrice.isFinite() && it.currentPrice >= 0.0
            ) { "В портфеле обнаружены некорректные данные позиции." }
        }

        operations.forEach {
            require(it.quantity.isFinite() && it.price.isFinite() && it.commission.isFinite()) {
                "В истории операций обнаружены некорректные числовые данные."
            }
        }
        payouts.forEach {
            require(
                it.amountPerUnit.isFinite() && it.quantity.isFinite() &&
                    it.totalAmount.isFinite() && it.taxAmount.isFinite() &&
                    (it.reportedNetAmount == null || it.reportedNetAmount.isFinite())
            ) { "В истории выплат обнаружены некорректные числовые данные." }
        }
        history.forEach {
            require(
                it.assetsValue.isFinite() && it.cashValue.isFinite() &&
                    it.totalValue.isFinite() && it.externalFlow.isFinite()
            ) { "В истории портфеля обнаружены некорректные числовые данные." }
        }

        val assetsValue = assets.sumOf { it.quantity * it.currentPrice }
        val totalValue = assetsValue + cash
        require(assetsValue.isFinite() && totalValue.isFinite()) {
            "Не удалось рассчитать стоимость портфеля."
        }

        val positionsJson = JSONArray()
        assets.forEach { asset ->
            positionsJson.put(JSONObject()
                .put("ticker", asset.ticker)
                .put("name", asset.name)
                .put("assetType", asset.assetType)
                .put("currency", asset.currency)
                .put("quantity", asset.quantity)
                .put("averagePrice", asset.averagePrice)
                .put("currentPrice", asset.currentPrice)
                .put("marketValue", asset.quantity * asset.currentPrice)
                .put("costBasis", asset.quantity * asset.averagePrice)
                .put("updatedAt", asset.updatedAt))
        }

        val operationsJson = JSONArray()
        val selectedOperations = operations.takeLast(MAX_OPERATIONS)
        selectedOperations.forEach { operation ->
            operationsJson.put(JSONObject()
                .put("date", operation.operationDate)
                .put("settlementDate", operation.settlementDate ?: JSONObject.NULL)
                .put("type", operation.operationType)
                .put("ticker", operation.ticker ?: JSONObject.NULL)
                .put("quantity", operation.quantity)
                .put("price", operation.price)
                .put("commission", operation.commission))
        }

        val payoutsJson = JSONArray()
        val selectedPayouts = payouts.takeLast(MAX_PAYOUTS)
        selectedPayouts.forEach { payout ->
            payoutsJson.put(JSONObject()
                .put("ticker", payout.ticker)
                .put("type", payout.payoutType)
                .put("amountPerUnit", payout.amountPerUnit)
                .put("quantity", payout.quantity)
                .put("totalAmount", payout.totalAmount)
                .put("taxAmount", payout.taxAmount)
                .put("expectedDate", payout.expectedDate ?: JSONObject.NULL)
                .put("actualDate", payout.actualDate ?: JSONObject.NULL)
                .put("recordDate", payout.recordDate ?: JSONObject.NULL)
                .put("status", payout.status)
                .put("reportedNetAmount", payout.reportedNetAmount ?: JSONObject.NULL))
        }

        val historyJson = JSONArray()
        val selectedHistory = history.takeLast(MAX_HISTORY_POINTS)
        selectedHistory.forEach { point ->
            historyJson.put(JSONObject()
                .put("date", point.dateKey)
                .put("capturedAt", point.capturedAt)
                .put("assetsValue", point.assetsValue)
                .put("cashValue", point.cashValue)
                .put("totalValue", point.totalValue)
                .put("externalFlow", point.externalFlow))
        }

        val payload = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("appVersion", appVersion)
            .put("baseCurrency", "RUB")
            .put("capturedAt", capturedAt)
            .put("summary", JSONObject()
                .put("assetsValue", assetsValue)
                .put("cashValue", cash)
                .put("totalValue", totalValue))
            .put("positions", positionsJson)
            .put("operations", operationsJson)
            .put("operationsTruncated", operations.size > selectedOperations.size)
            .put("payouts", payoutsJson)
            .put("payoutsTruncated", payouts.size > selectedPayouts.size)
            .put("history", historyJson)
            .put("historyTruncated", history.size > selectedHistory.size)

        val json = payload.toString()
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..MAX_PAYLOAD_BYTES) {
            "Снимок портфеля превышает допустимый размер 1 МБ."
        }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

        return SyncSnapshotEnvelope(
            schemaVersion = SCHEMA_VERSION,
            appVersion = appVersion,
            capturedAt = capturedAt,
            payloadJson = json,
            sha256 = digest,
            payloadBytes = bytes.size
        )
    }
}
