package com.example.tzlookup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.time.ZoneId
import kotlin.random.Random
import kotlin.system.measureNanoTime

class TimezoneLookupTest {

    companion object {
        private lateinit var index: XzBlockTzIndex

        @JvmStatic
        @BeforeClass
        fun setup() {
            val file = File("src/main/assets/timezone.tzx")
            require(file.exists()) { "Missing timezone.tzx in src/main/assets/" }
            val mapped = RandomAccessFile(file, "r").channel.use { ch ->
                ch.map(FileChannel.MapMode.READ_ONLY, 0L, ch.size()).order(ByteOrder.LITTLE_ENDIAN)
            }
            index = XzBlockTzIndex.fromMappedBuffer(mapped)
        }
    }

    @Test
    fun `test Vietnam cities`() = runTest {
        assertEquals(ZoneId.of("Asia/Ho_Chi_Minh"), index.lookupFirst(10.7769, 106.7009))
        val hanoi = index.lookupFirst(21.0285, 105.8542)
        assertTrue(hanoi in setOf(ZoneId.of("Asia/Ho_Chi_Minh"), ZoneId.of("Asia/Bangkok")))
    }

    @Test
    fun `test enclave hole Vatican inside Rome`() = runTest {
        assertEquals(ZoneId.of("Europe/Vatican"), index.lookupFirst(41.9029, 12.4534))
        assertEquals(ZoneId.of("Europe/Rome"), index.lookupFirst(41.9000, 12.4964))
    }

    @Test
    fun `test suggestion list for certain vs border locations`() = runTest {
        val hcm = index.suggestZones(10.7769, 106.7009, 100.0)
        assertEquals(1, hcm.size)
        assertEquals("Asia/Ho_Chi_Minh", hcm.first().zoneName)
        assertTrue(hcm.first().isExactMatch)

        val romeNearVatican = index.suggestZones(41.9000, 12.4964, 5_000.0)
        assertTrue("Expected multiple suggestions near Vatican, got $romeNearVatican", romeNearVatican.size > 1)
        assertEquals("Europe/Rome", romeNearVatican.first().zoneName)
        assertTrue(romeNearVatican.any { it.zoneName == "Europe/Vatican" && !it.isExactMatch })
    }

    @Test
    fun `test antimeridian boundary`() = runTest {
        index.lookupFirst(0.0, 180.0)
        index.lookupFirst(0.0, -180.0)
    }

    @Test
    fun `stress test 1000 random global coordinates concurrently`() = runTest {
        val rng = Random(42)
        val coords = List(1000) {
            rng.nextDouble(-85.0, 85.0) to rng.nextDouble(-180.0, 180.0)
        }

        val elapsedMs = measureNanoTime {
            // Chạy song song 1000 điểm ngẫu nhiên toàn cầu trên Dispatchers.Default
            coords.chunked(50).map { batch ->
                async(Dispatchers.Default) {
                    batch.forEach { (lat, lon) ->
                        index.lookupFirst(lat, lon)
                    }
                }
            }.awaitAll()
        } / 1_000_000.0

        println("Stress test 1000 random global points: $elapsedMs ms")
        assertTrue("Stress test too slow: $elapsedMs ms", elapsedMs < 5000.0)
    }

    @Test
    fun `benchmark 10000 sync lookups`() {
        index.lookupFirstSync(10.7769, 106.7009)
        index.lookupFirstSync(41.9029, 12.4534)

        val totalNs = measureNanoTime {
            repeat(5000) {
                index.lookupFirstSync(10.7769, 106.7009)
                index.lookupFirstSync(41.9029, 12.4964)
            }
        }
        val avgMicros = (totalNs / 10_000.0) / 1_000.0
        println("Avg sync lookup time: $avgMicros µs")
        assertTrue("Too slow: $avgMicros µs", avgMicros < 50.0)
    }
}
