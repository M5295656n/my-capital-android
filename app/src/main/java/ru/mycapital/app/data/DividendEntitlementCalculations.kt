package ru.mycapital.app.data

/** Reverse executed trades strictly after the dividend registry cutoff. */
internal fun dividendEntitledQuantity(currentQuantity: Double, recordDate: Long?, operations: List<OperationEntity>): Double {
    if (!currentQuantity.isFinite() || currentQuantity <= 0.0) return 0.0
    if (recordDate == null) return currentQuantity
    var netTradesAfterRecordDate = 0.0
    operations.forEach { operation ->
        if (operation.operationDate <= recordDate || !operation.quantity.isFinite() || operation.quantity <= 0.0) return@forEach
        when (operation.operationType) {
            "Покупка" -> netTradesAfterRecordDate += operation.quantity
            "Продажа" -> netTradesAfterRecordDate -= operation.quantity
        }
    }
    return (currentQuantity - netTradesAfterRecordDate).coerceIn(0.0, currentQuantity)
}
