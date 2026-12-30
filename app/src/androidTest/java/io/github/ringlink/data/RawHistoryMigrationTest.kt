package io.github.ringlink.data

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ringlink.protocol.Frame
import io.github.ringlink.protocol.HistoryPage
import io.github.ringlink.protocol.RingClock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual Room schema validator, unique constraints and transaction on the device. */
@RunWith(AndroidJUnit4::class)
class RawHistoryMigrationTest {
    private inline fun RingDatabase.whileOpen(block: (RingDatabase) -> Unit) {
        try {
            block(this)
        } finally {
            close()
        }
    }

    @Test fun upgradeAndReopenAtAckBoundary() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "history-upgrade-test.db"
        fun open() = Room.databaseBuilder(context, RingDatabase::class.java, name)
            .addMigrations(RingDatabase.MIGRATION_6_7)
            .build()
        context.deleteDatabase(name)
        try {
            // The v6 schema is exactly v7 without raw_history. Seed an already exported row.
            open().whileOpen { db ->
                db.dao().insertSport(listOf(SportEntity("A", 100L, 65, 3, exportedAt = 1234L)))
            }
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                db.execSQL("DROP TABLE raw_history")
                db.execSQL("DROP TABLE room_master_table")
                db.version = 6
            }
            val bytes = ByteArray(27).apply {
                this[0] = 0x4c
                this[6] = 100
                this[7] = 65
                this[lastIndex] = Frame.xorTrailer(this, lastIndex)
            }
            val clock = RingClock()
            val page = HistoryPage.decode(bytes, 0, clock.toEpochMillis(200), "test", clock)
            open().whileOpen { db ->
                val dao = db.dao()
                assertEquals(1234L, dao.allSport().single().exportedAt)
                assertTrue(dao.rawAfter("", 10).isEmpty())
                val receipt = RingRepository(dao).sinkFor("A").commitPage(page)
                assertFalse(receipt.replay)
                assertEquals(1, receipt.epochs)
                assertEquals(1, dao.pendingCountForRing("A"))
            }
            // The first transaction committed but no ACK was sent. A repeat must remain harmless.
            open().whileOpen { db ->
                val dao = db.dao()
                val repo = RingRepository(dao)
                val repeated = repo.sinkFor("A").commitPage(page)
                assertTrue(repeated.replay)
                assertEquals(0, repeated.epochs)
                assertArrayEquals(bytes, dao.rawAfter("", 10).single().payload)
                assertTrue(repo.timelinesVerified(clock.epoch()))
                // A second ring with only stale data cannot borrow A's timestamp confirmation.
                repo.sinkFor("B").commitPage(HistoryPage.decode(bytes, 0, clock.toEpochMillis(9000), null, clock))
                assertFalse(repo.timelinesVerified(clock.epoch()))
                assertEquals(2L, dao.countEpochs())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
