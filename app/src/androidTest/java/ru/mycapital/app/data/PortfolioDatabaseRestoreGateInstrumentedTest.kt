package ru.mycapital.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PortfolioDatabaseRestoreGateInstrumentedTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PortfolioDatabase.endRestore()
        PortfolioDatabase.closeForRestore()
        context.deleteDatabase("my_capital.db")
    }

    @After
    fun tearDown() {
        PortfolioDatabase.endRestore()
        PortfolioDatabase.closeForRestore()
        context.deleteDatabase("my_capital.db")
    }

    @Test
    fun blocksNewRoomInstanceUntilRestoreFinishes() {
        val original = PortfolioDatabase.getInstance(context)
        original.openHelper.writableDatabase

        assertSame(original, PortfolioDatabase.beginRestore())
        assertThrows(IllegalStateException::class.java) {
            PortfolioDatabase.beginRestore()
        }
        assertThrows(IllegalStateException::class.java) {
            PortfolioDatabase.getInstance(context)
        }

        PortfolioDatabase.closeForRestore()
        assertThrows(IllegalStateException::class.java) {
            PortfolioDatabase.getInstance(context)
        }

        PortfolioDatabase.endRestore()
        val reopened = PortfolioDatabase.getInstance(context)
        assertNotNull(reopened)
        original.close()
        reopened.openHelper.writableDatabase
    }
}
