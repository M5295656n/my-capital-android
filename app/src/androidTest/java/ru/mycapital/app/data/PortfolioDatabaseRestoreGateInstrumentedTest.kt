package ru.mycapital.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
    fun restoreWaitsUntilAnActiveBackupSnapshotFinishes() {
        PortfolioDatabase.getInstance(context).openHelper.writableDatabase
        val snapshotEntered = CountDownLatch(1)
        val finishSnapshot = CountDownLatch(1)
        val restoreEntered = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(2)

        try {
            executor.submit {
                try {
                    PortfolioDatabase.withBackupSnapshot {
                        snapshotEntered.countDown()
                        check(finishSnapshot.await(5, TimeUnit.SECONDS)) {
                            "Backup snapshot test timed out."
                        }
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            assertTrue(snapshotEntered.await(5, TimeUnit.SECONDS))

            executor.submit {
                try {
                    PortfolioDatabase.beginRestore()
                    try {
                        restoreEntered.countDown()
                    } finally {
                        PortfolioDatabase.endRestore()
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }

            assertFalse(restoreEntered.await(150, TimeUnit.MILLISECONDS))
            finishSnapshot.countDown()
            assertTrue(restoreEntered.await(5, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Concurrent backup/restore failed.", it) }
        } finally {
            finishSnapshot.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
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
