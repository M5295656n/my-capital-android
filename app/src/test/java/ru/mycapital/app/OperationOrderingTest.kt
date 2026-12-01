package ru.mycapital.app

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.mycapital.app.data.OperationEntity
import java.util.Calendar
import java.util.TimeZone

class OperationOrderingTest {
    @Test
    fun showsNewestDaysAndLatestEventsFirstWithinEachDay() {
        val olderDay = dayAt(2026, Calendar.NOVEMBER, 29)
        val newerDay = dayAt(2026, Calendar.NOVEMBER, 30)
        val operations = listOf(
            operation(id = 3, type = "Пополнение", date = newerDay),
            operation(id = 4, type = "Покупка", date = newerDay + 19 * 60 * 60 * 1000L),
            operation(id = 1, type = "Пополнение", date = olderDay),
            operation(id = 2, type = "Покупка", date = olderDay + 19 * 60 * 60 * 1000L)
        )

        val ordered = sortOperationsChronologically(operations)

        assertEquals(listOf(4L, 3L, 2L, 1L), ordered.map { it.id })
        assertEquals(
            listOf("Покупка", "Пополнение", "Покупка", "Пополнение"),
            ordered.map { it.operationType }
        )
    }

    private fun dayAt(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(TimeZone.getDefault()).apply {
            set(year, month, day, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun operation(id: Long, type: String, date: Long) = OperationEntity(
        id = id,
        assetId = null,
        operationType = type,
        ticker = null,
        quantity = 0.0,
        price = 0.0,
        operationDate = date
    )
}
