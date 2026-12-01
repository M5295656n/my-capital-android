package ru.mycapital.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PortfolioDatabaseVersionTest {
    @Test
    fun currentRoomSchemaVersionIsDeclaredOnceForDatabaseAndBackup() {
        // Room and backup validation share this version; v21 records import timestamps for external cash flows.
        assertEquals(21, PORTFOLIO_DATABASE_VERSION)
    }
}
