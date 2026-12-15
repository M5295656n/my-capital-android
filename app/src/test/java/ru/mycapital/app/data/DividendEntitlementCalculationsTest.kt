package ru.mycapital.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class DividendEntitlementCalculationsTest {
    @Test fun purchaseAfterRecordDateIsNotEligible() {
        val operations = listOf(OperationEntity(assetId=1L, operationType="Покупка", ticker="LKOH", quantity=1.0, price=5000.0, operationDate=101L))
        assertEquals(0.0, dividendEntitledQuantity(1.0, 100L, operations), 0.000001)
    }
    @Test fun purchaseBeforeRecordDateIsEligible() {
        val operations = listOf(OperationEntity(assetId=1L, operationType="Покупка", ticker="LKOH", quantity=1.0, price=5000.0, operationDate=99L))
        assertEquals(1.0, dividendEntitledQuantity(1.0, 100L, operations), 0.000001)
    }
    @Test fun saleAfterRecordDateKeepsEarnedEntitlement() {
        val operations = listOf(OperationEntity(assetId=1L, operationType="Продажа", ticker="LKOH", quantity=1.0, price=5000.0, operationDate=101L))
        assertEquals(1.0, dividendEntitledQuantity(0.0, 100L, operations), 0.000001)
    }
    @Test fun netTradesAfterCutoffAreReversed() {
        val operations = listOf(
            OperationEntity(assetId=1L, operationType="Покупка", ticker="LKOH", quantity=2.0, price=5000.0, operationDate=101L),
            OperationEntity(assetId=1L, operationType="Продажа", ticker="LKOH", quantity=1.0, price=5000.0, operationDate=102L)
        )
        assertEquals(2.0, dividendEntitledQuantity(3.0, 100L, operations), 0.000001)
    }
}
