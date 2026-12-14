package com.tzlookup

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt

internal class XzBlockTzIndex private constructor(
    private val mappedFile: ByteBuffer,
    private val cols: Int,
    private val rows: Int,
    private val zoneNames: Array<String>,
    private val zones: Array<ZoneId?>,
    private val dirOffset: Int
) {
    private val blockCache = object : LruCache<Int, DecodedBlock>(6) {}
    private val decodeMutexes = Array(16) { Mutex() }

    suspend fun lookupFirstName(lat: Double, lon: Double): String? {
        val col = ((lon + 180.0) / 5.0).toInt().coerceIn(0, cols - 1)
        val row = ((lat + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val blockId = row * cols + col

        val entryPos = dirOffset + blockId * 8
        val valOrOffset = mappedFile.getInt(entryPos)
        val compressedLen = mappedFile.getInt(entryPos + 4)

        if (compressedLen == 0 && valOrOffset == 0) return null
        if (compressedLen == 0 && (valOrOffset and 0x80000000.toInt()) != 0) {
            return zoneNames[valOrOffset and 0x7FFFFFFF]
        }

        val block = getOrDecodeBlockAsync(blockId, valOrOffset, compressedLen)
        val blockLonMin = -180.0 + col * 5.0
        val blockLatMin = -90.0 + row * 5.0
        val qLon = (lon * SCALE).roundToInt()
        val qLat = (lat * SCALE).roundToInt()

        val zIdx = block.findFirstZoneIndex(lat, lon, blockLatMin, blockLonMin, qLon, qLat)
        return if (zIdx >= 0) zoneNames[zIdx] else null
    }

    suspend fun lookupFirst(lat: Double, lon: Double): ZoneId? {
        val col = ((lon + 180.0) / 5.0).toInt().coerceIn(0, cols - 1)
        val row = ((lat + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val blockId = row * cols + col

        val entryPos = dirOffset + blockId * 8
        val valOrOffset = mappedFile.getInt(entryPos)
        val compressedLen = mappedFile.getInt(entryPos + 4)

        if (compressedLen == 0 && valOrOffset == 0) return null
        if (compressedLen == 0 && (valOrOffset and 0x80000000.toInt()) != 0) {
            return zones[valOrOffset and 0x7FFFFFFF]
        }

        val block = getOrDecodeBlockAsync(blockId, valOrOffset, compressedLen)
        val blockLonMin = -180.0 + col * 5.0
        val blockLatMin = -90.0 + row * 5.0
        val qLon = (lon * SCALE).roundToInt()
        val qLat = (lat * SCALE).roundToInt()

        val zIdx = block.findFirstZoneIndex(lat, lon, blockLatMin, blockLonMin, qLon, qLat)
        return if (zIdx >= 0) zones[zIdx] else null
    }

    fun lookupFirstSync(lat: Double, lon: Double): ZoneId? {
        val col = ((lon + 180.0) / 5.0).toInt().coerceIn(0, cols - 1)
        val row = ((lat + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val blockId = row * cols + col

        val entryPos = dirOffset + blockId * 8
        val valOrOffset = mappedFile.getInt(entryPos)
        val compressedLen = mappedFile.getInt(entryPos + 4)

        if (compressedLen == 0 && valOrOffset == 0) return null
        if (compressedLen == 0 && (valOrOffset and 0x80000000.toInt()) != 0) {
            return zones[valOrOffset and 0x7FFFFFFF]
        }

        val block = getOrDecodeBlockSync(blockId, valOrOffset, compressedLen)
        val blockLonMin = -180.0 + col * 5.0
        val blockLatMin = -90.0 + row * 5.0
        val qLon = (lon * SCALE).roundToInt()
        val qLat = (lat * SCALE).roundToInt()

        val zIdx = block.findFirstZoneIndex(lat, lon, blockLatMin, blockLonMin, qLon, qLat)
        return if (zIdx >= 0) zones[zIdx] else null
    }

    suspend fun lookupAll(lat: Double, lon: Double): List<ZoneId> {
        val col = ((lon + 180.0) / 5.0).toInt().coerceIn(0, cols - 1)
        val row = ((lat + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val blockId = row * cols + col

        val entryPos = dirOffset + blockId * 8
        val valOrOffset = mappedFile.getInt(entryPos)
        val compressedLen = mappedFile.getInt(entryPos + 4)

        if (compressedLen == 0 && valOrOffset == 0) return emptyList()
        if (compressedLen == 0 && (valOrOffset and 0x80000000.toInt()) != 0) {
            return listOfNotNull(zones[valOrOffset and 0x7FFFFFFF])
        }

        val block = getOrDecodeBlockAsync(blockId, valOrOffset, compressedLen)
        val blockLonMin = -180.0 + col * 5.0
        val blockLatMin = -90.0 + row * 5.0
        val qLon = (lon * SCALE).roundToInt()
        val qLat = (lat * SCALE).roundToInt()

        return block.findAllZoneIndices(lat, lon, blockLatMin, blockLonMin, qLon, qLat)
            .mapNotNull { zones[it] }
    }

    suspend fun suggestZones(lat: Double, lon: Double, radiusMeters: Double): List<TimezoneSuggestion> {
        val safeRadius = radiusMeters.coerceAtLeast(0.0)
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.01)
        val dLatDeg = safeRadius / 111_320.0
        val dLonDeg = (safeRadius / (111_320.0 * cosLat)).coerceAtMost(180.0)
        val qDLat = (dLatDeg * SCALE).roundToInt()
        val qDLon = (dLonDeg * SCALE).roundToInt()

        val minRow = (((lat - dLatDeg).coerceAtLeast(-90.0) + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val maxRow = (((lat + dLatDeg).coerceAtMost(89.999999) + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val rawMinCol = floor((lon - dLonDeg + 180.0) / 5.0).toInt()
        val rawMaxCol = minOf(floor((lon + dLonDeg + 180.0) / 5.0).toInt(), rawMinCol + cols - 1)

        val bestDistByZone = ZoneDistAccumulator()

        for (row in minRow..maxRow) {
            val blockLatMin = -90.0 + row * 5.0
            for (c in rawMinCol..rawMaxCol) {
                val col = ((c % cols) + cols) % cols
                val blockLonMin = -180.0 + col * 5.0
                val effLon = when {
                    c < 0 -> lon + 360.0
                    c >= cols -> lon - 360.0
                    else -> lon
                }

                val blockId = row * cols + col
                val entryPos = dirOffset + blockId * 8
                val valOrOffset = mappedFile.getInt(entryPos)
                val compressedLen = mappedFile.getInt(entryPos + 4)

                if (compressedLen == 0 && valOrOffset == 0) continue
                if (compressedLen == 0 && (valOrOffset and 0x80000000.toInt()) != 0) {
                    val zIdx = valOrOffset and 0x7FFFFFFF
                    val dist = DecodedBlock.distanceToRectMeters(
                        lat, effLon,
                        blockLatMin, blockLonMin,
                        blockLatMin + 5.0, blockLonMin + 5.0,
                        cosLat
                    )
                    if (dist <= safeRadius) {
                        bestDistByZone.record(zIdx, dist)
                    }
                    continue
                }

                val block = getOrDecodeBlockAsync(blockId, valOrOffset, compressedLen)
                val qLon = (effLon * SCALE).roundToInt()
                val qLat = (lat * SCALE).roundToInt()
                block.collectSuggestions(
                    lat, effLon, blockLatMin, blockLonMin,
                    qLon, qLat, dLatDeg, dLonDeg, qDLat, qDLon,
                    cosLat, safeRadius, bestDistByZone
                )
            }
        }

        return bestDistByZone.toSuggestions(zones, zoneNames)
    }

    fun suggestZonesSync(lat: Double, lon: Double, radiusMeters: Double): List<TimezoneSuggestion> {
        val safeRadius = radiusMeters.coerceAtLeast(0.0)
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.01)
        val dLatDeg = safeRadius / 111_320.0
        val dLonDeg = (safeRadius / (111_320.0 * cosLat)).coerceAtMost(180.0)
        val qDLat = (dLatDeg * SCALE).roundToInt()
        val qDLon = (dLonDeg * SCALE).roundToInt()

        val minRow = (((lat - dLatDeg).coerceAtLeast(-90.0) + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val maxRow = (((lat + dLatDeg).coerceAtMost(89.999999) + 90.0) / 5.0).toInt().coerceIn(0, rows - 1)
        val rawMinCol = floor((lon - dLonDeg + 180.0) / 5.0).toInt()
        val rawMaxCol = minOf(floor((lon + dLonDeg + 180.0) / 5.0).toInt(), rawMinCol + cols - 1)

        val bestDistByZone = ZoneDistAccumulator()

        for (row in minRow..maxRow) {
            val blockLatMin = -90.0 + row * 5.0
            for (c in rawMinCol..rawMaxCol) {
                val col = ((c % cols) + cols) % cols
                val blockLonMin = -180.0 + col * 5.0
                val effLon = when {
                    c < 0 -> lon + 360.0
                    c >= cols -> lon - 360.0
                    else -> lon
                }

                val blockId = row * cols + col
                val entryPos = dirOffset + blockId * 8
                val valOrOffset = mappedFile.getInt(entryPos)
                val compressedLen = mappedFile.getInt(entryPos + 4)

                if (compressedLen == 0 && valOrOffset == 0) continue
                if (compressedLen == 0 && (valOrOffset and 0x80000000.toInt()) != 0) {
                    val zIdx = valOrOffset and 0x7FFFFFFF
                    val dist = DecodedBlock.distanceToRectMeters(
                        lat, effLon,
                        blockLatMin, blockLonMin,
                        blockLatMin + 5.0, blockLonMin + 5.0,
                        cosLat
                    )
                    if (dist <= safeRadius) {
                        bestDistByZone.record(zIdx, dist)
                    }
                    continue
                }

                val block = getOrDecodeBlockSync(blockId, valOrOffset, compressedLen)
                val qLon = (effLon * SCALE).roundToInt()
                val qLat = (lat * SCALE).roundToInt()
                block.collectSuggestions(
                    lat, effLon, blockLatMin, blockLonMin,
                    qLon, qLat, dLatDeg, dLonDeg, qDLat, qDLon,
                    cosLat, safeRadius, bestDistByZone
                )
            }
        }

        return bestDistByZone.toSuggestions(zones, zoneNames)
    }

    fun allZones(): Array<ZoneId?> = zones

    fun clearCache() {
        blockCache.evictAll()
    }

    private suspend fun getOrDecodeBlockAsync(blockId: Int, offset: Int, len: Int): DecodedBlock {
        blockCache.get(blockId)?.let { return it }
        return decodeMutexes[blockId and 15].withLock {
            blockCache.get(blockId)?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                decodeXzBlockStreaming(offset, len).also { blockCache.put(blockId, it) }
            }
        }
    }

    private fun getOrDecodeBlockSync(blockId: Int, offset: Int, len: Int): DecodedBlock {
        return blockCache.get(blockId) ?: synchronized(blockCache) {
            blockCache.get(blockId) ?: decodeXzBlockStreaming(offset, len).also {
                blockCache.put(blockId, it)
            }
        }
    }

    private fun decodeXzBlockStreaming(offset: Int, len: Int): DecodedBlock {
        val sliceStream = MappedSliceInputStream(mappedFile, offset, len)
        XZInputStream(sliceStream).use { xz ->
            val reader = FastBufferedReader(xz)
            val subGrid = ShortArray(100) { reader.readUShortLE().toShort() }
            val polyCount = reader.readUShortLE()
            val polygons = Array(polyCount) {
                val zIdx = reader.readUShortLE()
                val minLon = reader.readIntLE()
                val minLat = reader.readIntLE()
                val maxLon = reader.readIntLE()
                val maxLat = reader.readIntLE()
                val ringCount = reader.readUShortLE()

                val rings = Array(ringCount) {
                    val ptCount = reader.readVarint()
                    val flatCoords = IntArray(ptCount shl 1)
                    var prevX = 0
                    var prevY = 0
                    for (i in 0 until ptCount) {
                        prevX += zigzagDecode(reader.readVarint())
                        prevY += zigzagDecode(reader.readVarint())
                        flatCoords[i shl 1] = prevX
                        flatCoords[(i shl 1) + 1] = prevY
                    }
                    flatCoords
                }
                DecodedPolygon(zIdx, minLon, minLat, maxLon, maxLat, rings)
            }
            return DecodedBlock(subGrid, polygons)
        }
    }

    private fun zigzagDecode(u: Int): Int = (u ushr 1) xor -(u and 1)

    /**
     * Đọc trực tiếp trên mảng byte L1-cache (8KB), giảm số lần gọi virtual method khi đọc Varint/Int32.
     */
    private class FastBufferedReader(private val input: InputStream) {
        private val buf = ByteArray(8192)
        private var pos = 0
        private var limit = 0

        private fun nextByte(): Int {
            if (pos >= limit) {
                limit = input.read(buf, 0, buf.size)
                pos = 0
                if (limit <= 0) throw EOFException("Unexpected EOF in TZX block")
            }
            return buf[pos++].toInt() and 0xFF
        }

        fun readUShortLE(): Int {
            val b0 = nextByte()
            val b1 = nextByte()
            return b0 or (b1 shl 8)
        }

        fun readIntLE(): Int {
            val b0 = nextByte()
            val b1 = nextByte()
            val b2 = nextByte()
            val b3 = nextByte()
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readVarint(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val b = nextByte()
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return result
        }
    }

    /**
     * Bulk copy trực tiếp từ MappedByteBuffer bằng slice.get(dst, off, len) -> nhanh hơn vòng lặp từng byte 10-20x.
     */
    private class MappedSliceInputStream(
        source: ByteBuffer,
        startOffset: Int,
        private val length: Int
    ) : InputStream() {
        private val slice: ByteBuffer = source.duplicate().apply {
            position(startOffset)
            limit(startOffset + length)
        }
        private var remaining = length

        override fun read(): Int {
            if (remaining <= 0) return -1
            remaining--
            return slice.get().toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = minOf(len, remaining)
            slice.get(b, off, toRead)
            remaining -= toRead
            return toRead
        }
    }

    companion object {
        private const val SCALE = 10_000_000.0

        private val LEGACY_ALIASES = mapOf(
            "America/Coyhaique" to "America/Punta_Arenas",
            "America/Ciudad_Juarez" to "America/Ojinaga",
            "Europe/Kyiv" to "Europe/Kiev",
            "Pacific/Kanton" to "Pacific/Enderbury",
            "Asia/Qostanay" to "Asia/Qyzylorda"
        )

        private fun resolveSafeZoneId(id: String): ZoneId? {
            return runCatching { ZoneId.of(id) }.getOrElse {
                val alias = LEGACY_ALIASES[id]
                if (alias != null) runCatching { ZoneId.of(alias) }.getOrNull() else null
            }
        }

        fun fromMappedBuffer(raw: ByteBuffer): XzBlockTzIndex {
            val buf = raw.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }
            require(magic.contentEquals("TZX1".toByteArray())) { "Invalid TZX file format" }

            val cols = buf.short.toInt() and 0xFFFF
            val rows = buf.short.toInt() and 0xFFFF
            val zoneCount = buf.short.toInt() and 0xFFFF
            buf.short

            val zoneNames = Array(zoneCount) {
                val len = buf.short.toInt() and 0xFFFF
                val bytes = ByteArray(len)
                buf.get(bytes)
                String(bytes, Charsets.UTF_8)
            }
            val zones = Array(zoneCount) { i ->
                resolveSafeZoneId(zoneNames[i])
            }

            val dirOffset = buf.position()
            return XzBlockTzIndex(buf.order(ByteOrder.LITTLE_ENDIAN), cols, rows, zoneNames, zones, dirOffset)
        }
    }
}


internal class ZoneDistAccumulator {
    private var size = 0
    private var zoneIds = IntArray(8)
    private var dists = DoubleArray(8)

    fun isExact(zoneIdx: Int): Boolean {
        for (i in 0 until size) {
            if (zoneIds[i] == zoneIdx) return dists[i] == 0.0
        }
        return false
    }

    fun record(zoneIdx: Int, dist: Double) {
        for (i in 0 until size) {
            if (zoneIds[i] == zoneIdx) {
                if (dist < dists[i]) dists[i] = dist
                return
            }
        }
        if (size == zoneIds.size) {
            zoneIds = zoneIds.copyOf(size * 2)
            dists = dists.copyOf(size * 2)
        }
        zoneIds[size] = zoneIdx
        dists[size] = dist
        size++
    }

    fun toSuggestions(zones: Array<ZoneId?>, zoneNames: Array<String>): List<TimezoneSuggestion> {
        if (size == 0) return emptyList()
        val out = ArrayList<TimezoneSuggestion>(size)
        for (i in 0 until size) {
            val zIdx = zoneIds[i]
            val z = zones[zIdx] ?: continue
            val d = dists[i]
            out.add(TimezoneSuggestion(z, zoneNames[zIdx], isExactMatch = d == 0.0, distanceMeters = d))
        }
        out.sortWith(compareBy<TimezoneSuggestion> { it.distanceMeters }.thenBy { it.zoneName })
        return out
    }
}
