package com.example.tzlookup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

class FastTimezoneFinder(
    context: Context,
    private val assetFileName: String = "timezone.tzx"
) {
    private val appContext: Context = context.applicationContext
    private val initMutex = Mutex()

    @Volatile
    private var cachedIndex: XzBlockTzIndex? = null

    suspend fun warmUp() {
        ensureLoaded()
    }

    fun clearMemoryCache() {
        cachedIndex?.clearCache()
    }

    /** Trả về chuỗi IANA Zone ID chuẩn mới nhất (vd: "America/Coyhaique") kể cả trên máy Android cũ. */
    suspend fun getTimezoneId(lat: Double, lon: Double): String {
        validate(lat, lon)
        val normLat = lat.coerceIn(-90.0, 90.0)
        val normLon = normalizeLon(lon)
        val index = ensureLoaded()

        return withContext(Dispatchers.Default) {
            index.lookupFirstName(normLat, normLon) ?: nauticalTimezone(normLon).id
        }
    }

    suspend fun getTimezone(lat: Double, lon: Double): ZoneId {
        validate(lat, lon)
        val normLat = lat.coerceIn(-90.0, 90.0)
        val normLon = normalizeLon(lon)
        val index = ensureLoaded()

        return withContext(Dispatchers.Default) {
            index.lookupFirst(normLat, normLon) ?: nauticalTimezone(normLon)
        }
    }

    suspend fun getTimezones(lat: Double, lon: Double): List<ZoneId> {
        validate(lat, lon)
        val normLat = lat.coerceIn(-90.0, 90.0)
        val normLon = normalizeLon(lon)
        val index = ensureLoaded()

        return withContext(Dispatchers.Default) {
            index.lookupAll(normLat, normLon)
        }
    }

    /**
     * Trả về danh sách gợi ý múi giờ quanh tọa độ ([lat], [lon]) trong bán kính [radiusMeters]
     * để chống nhảy múi giờ (GPS jitter) khi đứng gần biên giới.
     * - Nếu list chỉ có 1 phần tử: vị trí chắc chắn nằm trong múi giờ đó.
     * - Nếu list có nhiều phần tử: phần tử đầu tiên là múi giờ tại đúng tọa độ (distanceMeters = 0.0),
     *   các phần tử tiếp theo là múi giờ lân cận sắp xếp theo khoảng cách tăng dần.
     */
    suspend fun suggestTimezones(
        lat: Double,
        lon: Double,
        radiusMeters: Double = 100.0
    ): List<TimezoneSuggestion> {
        validate(lat, lon)
        val normLat = lat.coerceIn(-90.0, 90.0)
        val normLon = normalizeLon(lon)
        val index = ensureLoaded()

        return withContext(Dispatchers.Default) {
            val suggestions = index.suggestZones(normLat, normLon, radiusMeters)
            if (suggestions.isNotEmpty()) {
                suggestions
            } else {
                val fallback = nauticalTimezone(normLon)
                listOf(TimezoneSuggestion(fallback, fallback.id, isExactMatch = true, distanceMeters = 0.0))
            }
        }
    }

    fun suggestTimezonesSync(
        lat: Double,
        lon: Double,
        radiusMeters: Double = 100.0
    ): List<TimezoneSuggestion> {
        validate(lat, lon)
        val normLat = lat.coerceIn(-90.0, 90.0)
        val normLon = normalizeLon(lon)
        val index = cachedIndex ?: ensureLoadedBlocking()
        val suggestions = index.suggestZonesSync(normLat, normLon, radiusMeters)
        return if (suggestions.isNotEmpty()) {
            suggestions
        } else {
            val fallback = nauticalTimezone(normLon)
            listOf(TimezoneSuggestion(fallback, fallback.id, isExactMatch = true, distanceMeters = 0.0))
        }
    }

    fun getTimezoneSync(lat: Double, lon: Double): ZoneId {
        validate(lat, lon)
        val normLat = lat.coerceIn(-90.0, 90.0)
        val normLon = normalizeLon(lon)
        val index = cachedIndex ?: ensureLoadedBlocking()
        return index.lookupFirstSync(normLat, normLon) ?: nauticalTimezone(normLon)
    }

    /**
     * Lấy thông tin Giờ mùa hè (DST) hiện tại và thời điểm nhảy giờ tiếp theo của một ZoneId.
     */
    fun getDstInfo(zone: ZoneId, at: Instant = Instant.now()): DstTransitionInfo {
        val rules = zone.rules
        val next = rules.nextTransition(at)
        return DstTransitionInfo(
            zoneId = zone,
            isCurrentlyDst = rules.isDaylightSavings(at),
            nextTransitionAt = next?.instant,
            offsetBefore = next?.offsetBefore,
            offsetAfter = next?.offsetAfter,
            shiftMinutes = next?.let { (it.duration.seconds / 60L).toInt() } ?: 0
        )
    }

    /**
     * Trả về danh sách tất cả các Zone trên thế giới sắp nhảy giờ DST trong [withinDays] ngày tới,
     * sắp xếp theo thời điểm nhảy gần nhất.
     */
    suspend fun getUpcomingDstTransitions(
        withinDays: Long = 30L,
        from: Instant = Instant.now()
    ): List<DstTransitionInfo> {
        val index = ensureLoaded()
        return withContext(Dispatchers.Default) {
            val cutoff = from.plus(withinDays, ChronoUnit.DAYS)
            val result = ArrayList<DstTransitionInfo>()
            val zones = index.allZones()
            for (i in zones.indices) {
                val zone = zones[i] ?: continue
                val rules = zone.rules
                val next = rules.nextTransition(from) ?: continue
                if (!next.instant.isAfter(cutoff)) {
                    result.add(
                        DstTransitionInfo(
                            zoneId = zone,
                            isCurrentlyDst = rules.isDaylightSavings(from),
                            nextTransitionAt = next.instant,
                            offsetBefore = next.offsetBefore,
                            offsetAfter = next.offsetAfter,
                            shiftMinutes = (next.duration.seconds / 60L).toInt()
                        )
                    )
                }
            }
            result.sortBy { it.nextTransitionAt }
            result
        }
    }

    /**
     * Coroutine Flow tự động ngủ đến đúng thời điểm nhảy DST của [zone] và bắn ra [DstTriggerEvent].
     */
    fun observeDstTrigger(zone: ZoneId): Flow<DstTriggerEvent> = flow {
        while (true) {
            val now = Instant.now()
            val next = zone.rules.nextTransition(now) ?: break
            var remainingMs = next.instant.toEpochMilli() - now.toEpochMilli()
            while (remainingMs > 0L) {
                val step = minOf(remainingMs, 3_600_000L) // Chia chunk mỗi 1h để an toàn với doze/clock drift
                delay(step)
                remainingMs = next.instant.toEpochMilli() - System.currentTimeMillis()
            }
            emit(
                DstTriggerEvent(
                    zoneId = zone,
                    triggeredAt = next.instant,
                    offsetBefore = next.offsetBefore,
                    offsetAfter = next.offsetAfter,
                    shiftMinutes = (next.duration.seconds / 60L).toInt()
                )
            )
        }
    }

    private suspend fun ensureLoaded(): XzBlockTzIndex {
        cachedIndex?.let { return it }
        return initMutex.withLock {
            cachedIndex?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                loadFromAssets().also { cachedIndex = it }
            }
        }
    }

    @Synchronized
    private fun ensureLoadedBlocking(): XzBlockTzIndex {
        cachedIndex?.let { return it }
        return loadFromAssets().also { cachedIndex = it }
    }

    private fun loadFromAssets(): XzBlockTzIndex {
        return try {
            appContext.assets.openFd(assetFileName).use { afd ->
                afd.createInputStream().channel.use { channel ->
                    val mapped = channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.length
                    ).order(ByteOrder.LITTLE_ENDIAN)
                    XzBlockTzIndex.fromMappedBuffer(mapped)
                }
            }
        } catch (_: java.io.FileNotFoundException) {
            // Fallback tự động nếu app nhúng quên thêm noCompress += "tzx": giải nén 1 lần ra filesDir để mmap
            val versionTag = runCatching {
                appContext.assets.open("data_version.txt").bufferedReader().use { it.readText().trim() }
            }.getOrDefault("v1")
            val cacheFile = java.io.File(appContext.filesDir, "tzlookup_${versionTag}.tzx")
            if (!cacheFile.exists() || cacheFile.length() == 0L) {
                appContext.filesDir.listFiles { f -> f.name.startsWith("tzlookup_") && f.name.endsWith(".tzx") }
                    ?.forEach { it.delete() }
                val tmp = java.io.File(appContext.filesDir, "tzlookup_${versionTag}.tmp")
                appContext.assets.open(assetFileName).use { input ->
                    tmp.outputStream().use { out -> input.copyTo(out, 32 * 1024) }
                }
                tmp.renameTo(cacheFile)
            }
            java.io.RandomAccessFile(cacheFile, "r").channel.use { channel ->
                val mapped = channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    0L,
                    channel.size()
                ).order(ByteOrder.LITTLE_ENDIAN)
                XzBlockTzIndex.fromMappedBuffer(mapped)
            }
        }
    }

    private fun validate(lat: Double, lon: Double) {
        require(!lat.isNaN() && !lon.isNaN()) { "Invalid coordinates: ($lat, $lon)" }
    }

    private fun normalizeLon(lon: Double): Double {
        var x = (lon + 180.0) % 360.0
        if (x < 0) x += 360.0
        return x - 180.0
    }

    private fun nauticalTimezone(lon: Double): ZoneId {
        val offset = (lon / 15.0).roundToInt().coerceIn(-12, 12)
        return NAUTICAL_ZONES[offset + 12]
    }

    companion object {
        private val NAUTICAL_ZONES: Array<ZoneId> = Array(25) { idx ->
            val offset = idx - 12
            val id = when {
                offset == 0 -> "Etc/GMT"
                offset > 0 -> "Etc/GMT-$offset"
                else -> "Etc/GMT+${-offset}"
            }
            ZoneId.of(id)
        }
    }
}
