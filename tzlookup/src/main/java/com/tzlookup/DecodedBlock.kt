package com.tzlookup

import kotlin.math.sqrt

internal class DecodedBlock(
    private val subGrid: ShortArray,
    private val polygons: Array<DecodedPolygon>
) {
    fun findFirstZoneIndex(
        lat: Double,
        lon: Double,
        blockLatMin: Double,
        blockLonMin: Double,
        qLon: Int,
        qLat: Int
    ): Int {
        val subCol = ((lon - blockLonMin) * 2.0).toInt().coerceIn(0, 9)
        val subRow = ((lat - blockLatMin) * 2.0).toInt().coerceIn(0, 9)
        val cellVal = subGrid[subRow * 10 + subCol].toInt() and 0xFFFF

        if (cellVal == 0xFFFF) return -1
        if ((cellVal and 0x8000) != 0) {
            return cellVal and 0x7FFF
        }

        for (i in polygons.indices) {
            val poly = polygons[i]
            if (poly.contains(qLon, qLat)) {
                return poly.zoneIdx
            }
        }
        return -1
    }

    fun findAllZoneIndices(
        lat: Double,
        lon: Double,
        blockLatMin: Double,
        blockLonMin: Double,
        qLon: Int,
        qLat: Int
    ): List<Int> {
        val subCol = ((lon - blockLonMin) * 2.0).toInt().coerceIn(0, 9)
        val subRow = ((lat - blockLatMin) * 2.0).toInt().coerceIn(0, 9)
        val cellVal = subGrid[subRow * 10 + subCol].toInt() and 0xFFFF

        if (cellVal == 0xFFFF) return emptyList()
        if ((cellVal and 0x8000) != 0) {
            return listOf(cellVal and 0x7FFF)
        }

        var matched: ArrayList<Int>? = null
        for (i in polygons.indices) {
            val poly = polygons[i]
            if (poly.contains(qLon, qLat)) {
                val list = matched ?: ArrayList<Int>(2).also { matched = it }
                if (poly.zoneIdx !in list) list.add(poly.zoneIdx)
            }
        }
        return matched ?: emptyList()
    }

    fun collectSuggestions(
        lat: Double,
        lon: Double,
        blockLatMin: Double,
        blockLonMin: Double,
        qLon: Int,
        qLat: Int,
        dLatDeg: Double,
        dLonDeg: Double,
        qDLat: Int,
        qDLon: Int,
        cosLat: Double,
        radiusMeters: Double,
        bestDistByZone: ZoneDistAccumulator
    ) {
        val minSubCol = (((lon - dLonDeg) - blockLonMin) * 2.0).toInt().coerceIn(0, 9)
        val maxSubCol = (((lon + dLonDeg) - blockLonMin) * 2.0).toInt().coerceIn(0, 9)
        val minSubRow = (((lat - dLatDeg) - blockLatMin) * 2.0).toInt().coerceIn(0, 9)
        val maxSubRow = (((lat + dLatDeg) - blockLatMin) * 2.0).toInt().coerceIn(0, 9)

        var allEmpty = true
        var singleZoneIdx = -2 // -2 = unset, -1 = mixed
        for (sr in minSubRow..maxSubRow) {
            val rowBase = sr * 10
            for (sc in minSubCol..maxSubCol) {
                val cellVal = subGrid[rowBase + sc].toInt() and 0xFFFF
                if (cellVal != 0xFFFF) {
                    allEmpty = false
                    if ((cellVal and 0x8000) != 0) {
                        val z = cellVal and 0x7FFF
                        if (singleZoneIdx == -2) singleZoneIdx = z
                        else if (singleZoneIdx != z) singleZoneIdx = -1
                    } else {
                        singleZoneIdx = -1
                    }
                } else if (singleZoneIdx >= 0) {
                    singleZoneIdx = -1
                }
            }
        }

        if (allEmpty) return
        if (singleZoneIdx >= 0) {
            val dist = distanceToRectMeters(
                lat, lon,
                blockLatMin + minSubRow * 0.5,
                blockLonMin + minSubCol * 0.5,
                blockLatMin + (maxSubRow + 1) * 0.5,
                blockLonMin + (maxSubCol + 1) * 0.5,
                cosLat
            )
            if (dist <= radiusMeters) {
                bestDistByZone.record(singleZoneIdx, dist)
            }
            return
        }

        for (i in polygons.indices) {
            val poly = polygons[i]
            if (bestDistByZone.isExact(poly.zoneIdx)) continue
            val dist = poly.minDistanceMeters(lat, lon, qLon, qLat, cosLat, radiusMeters, qDLon, qDLat)
            if (dist <= radiusMeters) {
                bestDistByZone.record(poly.zoneIdx, dist)
            }
        }
    }

    companion object {
        fun distanceToRectMeters(
            lat: Double,
            lon: Double,
            minLat: Double,
            minLon: Double,
            maxLat: Double,
            maxLon: Double,
            cosLat: Double
        ): Double {
            val cLat = lat.coerceIn(minLat, maxLat)
            val cLon = lon.coerceIn(minLon, maxLon)
            val dy = (lat - cLat) * 111_320.0
            val dx = (lon - cLon) * 111_320.0 * cosLat
            return sqrt(dx * dx + dy * dy)
        }
    }
}

internal class DecodedPolygon(
    val zoneIdx: Int,
    private val minLon: Int,
    private val minLat: Int,
    private val maxLon: Int,
    private val maxLat: Int,
    private val rings: Array<IntArray>
) {
    // Y-Stripes cho Outer Ring khi số đỉnh > 64 để tăng tốc Ray Casting 10-16x
    @Volatile
    private var outerStripes: Array<IntArray>? = null

    fun contains(qLon: Int, qLat: Int): Boolean {
        if (qLon < minLon || qLon > maxLon || qLat < minLat || qLat > maxLat) {
            return false
        }
        if (!isPointInOuterRing(qLon, qLat)) {
            return false
        }
        for (i in 1 until rings.size) {
            if (isPointInRingLinear(rings[i], qLon, qLat)) {
                return false
            }
        }
        return true
    }

    fun minDistanceMeters(
        lat: Double,
        lon: Double,
        qLon: Int,
        qLat: Int,
        cosLat: Double,
        radiusMeters: Double,
        qDLon: Int,
        qDLat: Int
    ): Double {
        if (qLon.toLong() < minLon.toLong() - qDLon ||
            qLon.toLong() > maxLon.toLong() + qDLon ||
            qLat.toLong() < minLat.toLong() - qDLat ||
            qLat.toLong() > maxLat.toLong() + qDLat
        ) {
            return Double.POSITIVE_INFINITY
        }
        if (contains(qLon, qLat)) return 0.0
        if (radiusMeters <= 0.0) return Double.POSITIVE_INFINITY

        val scaleX = 111_320.0 * cosLat
        val scaleY = 111_320.0
        val maxDistSq = radiusMeters * radiusMeters
        var minDistSq = Double.POSITIVE_INFINITY

        for (rIdx in rings.indices) {
            val coords = rings[rIdx]
            val ptCount = coords.size ushr 1
            if (ptCount < 2) continue

            val prevOffset = (ptCount - 1) shl 1
            var ax = (coords[prevOffset] / SCALE - lon) * scaleX
            var ay = (coords[prevOffset + 1] / SCALE - lat) * scaleY

            var i = 0
            while (i < coords.size) {
                val bx = (coords[i] / SCALE - lon) * scaleX
                val by = (coords[i + 1] / SCALE - lat) * scaleY

                val minX = if (ax < bx) ax else bx
                val maxX = if (ax > bx) ax else bx
                val minY = if (ay < by) ay else by
                val maxY = if (ay > by) ay else by
                if (minX <= radiusMeters && maxX >= -radiusMeters && minY <= radiusMeters && maxY >= -radiusMeters) {
                    val abx = bx - ax
                    val aby = by - ay
                val lenSq = abx * abx + aby * aby
                val t = if (lenSq > 0.0) ((-ax * abx - ay * aby) / lenSq).coerceIn(0.0, 1.0) else 0.0
                val dx = ax + t * abx
                val dy = ay + t * aby
                val dSq = dx * dx + dy * dy
                    if (dSq < minDistSq) {
                        minDistSq = dSq
                    }
                }

                ax = bx
                ay = by
                i += 2
            }
        }

        return if (minDistSq <= maxDistSq) sqrt(minDistSq) else Double.POSITIVE_INFINITY
    }

    private fun isPointInOuterRing(qLon: Int, qLat: Int): Boolean {
        val coords = rings[0]
        val ptCount = coords.size ushr 1
        if (ptCount <= 64 || maxLat <= minLat) {
            return isPointInRingLinear(coords, qLon, qLat)
        }

        val stripes = outerStripes ?: buildYStripes(coords, ptCount).also { outerStripes = it }
        val height = (maxLat.toLong() - minLat.toLong()).coerceAtLeast(1L)
        val stripeIdx = (((qLat.toLong() - minLat.toLong()) * NUM_STRIPES) / height)
            .toInt()
            .coerceIn(0, NUM_STRIPES - 1)

        val edges = stripes[stripeIdx]
        var inside = false
        val px = qLon.toLong()
        val py = qLat.toLong()

        var i = 0
        while (i < edges.size) {
            val x1 = edges[i].toLong()
            val y1 = edges[i + 1].toLong()
            val x2 = edges[i + 2].toLong()
            val y2 = edges[i + 3].toLong()

            if ((y1 > py) != (y2 > py)) {
                val dy = y2 - y1
                val lhs = (px - x1) * dy
                val rhs = (py - y1) * (x2 - x1)
                val isToLeft = if (dy > 0) lhs < rhs else lhs > rhs
                if (isToLeft) {
                    inside = !inside
                }
            }
            i += 4
        }
        return inside
    }

    private fun buildYStripes(coords: IntArray, ptCount: Int): Array<IntArray> {
        val height = (maxLat.toLong() - minLat.toLong()).coerceAtLeast(1L)
        val counts = IntArray(NUM_STRIPES)

        // Pass 1: Đếm chính xác số cạnh rơi vào từng dải ngang (không cấp phát List thừa)
        var prevOffset = (ptCount - 1) shl 1
        var y1 = coords[prevOffset + 1].toLong()
        var i = 0
        while (i < coords.size) {
            val y2 = coords[i + 1].toLong()
            if (y1 != y2) {
                val eMinY = if (y1 < y2) y1 else y2
                val eMaxY = if (y1 > y2) y1 else y2
                val s0 = (((eMinY - minLat) * NUM_STRIPES) / height).toInt().coerceIn(0, NUM_STRIPES - 1)
                val s1 = (((eMaxY - minLat) * NUM_STRIPES) / height).toInt().coerceIn(0, NUM_STRIPES - 1)
                for (s in s0..s1) counts[s]++
            }
            y1 = y2
            i += 2
        }

        val stripes = Array(NUM_STRIPES) { s -> IntArray(counts[s] * 4) }
        val cursors = IntArray(NUM_STRIPES)

        // Pass 2: Điền thẳng tọa độ cạnh [x1, y1, x2, y2] vào mảng nguyên thủy
        var x1 = coords[prevOffset]
        var py1 = coords[prevOffset + 1]
        i = 0
        while (i < coords.size) {
            val x2 = coords[i]
            val py2 = coords[i + 1]
            if (py1 != py2) {
                val eMinY = if (py1 < py2) py1.toLong() else py2.toLong()
                val eMaxY = if (py1 > py2) py1.toLong() else py2.toLong()
                val s0 = (((eMinY - minLat) * NUM_STRIPES) / height).toInt().coerceIn(0, NUM_STRIPES - 1)
                val s1 = (((eMaxY - minLat) * NUM_STRIPES) / height).toInt().coerceIn(0, NUM_STRIPES - 1)
                for (s in s0..s1) {
                    val arr = stripes[s]
                    val c = cursors[s]
                    arr[c] = x1
                    arr[c + 1] = py1
                    arr[c + 2] = x2
                    arr[c + 3] = py2
                    cursors[s] = c + 4
                }
            }
            x1 = x2
            py1 = py2
            i += 2
        }
        return stripes
    }

    private fun isPointInRingLinear(coords: IntArray, qLon: Int, qLat: Int): Boolean {
        val ptCount = coords.size ushr 1
        if (ptCount < 3) return false

        var inside = false
        val px = qLon.toLong()
        val py = qLat.toLong()

        val prevOffset = (ptCount - 1) shl 1
        var x1 = coords[prevOffset].toLong()
        var y1 = coords[prevOffset + 1].toLong()

        var i = 0
        while (i < coords.size) {
            val x2 = coords[i].toLong()
            val y2 = coords[i + 1].toLong()

            if ((y1 > py) != (y2 > py)) {
                val dy = y2 - y1
                val lhs = (px - x1) * dy
                val rhs = (py - y1) * (x2 - x1)
                val isToLeft = if (dy > 0) lhs < rhs else lhs > rhs
                if (isToLeft) {
                    inside = !inside
                }
            }
            x1 = x2
            y1 = y2
            i += 2
        }
        return inside
    }

    companion object {
        private const val NUM_STRIPES = 16
        private const val SCALE = 10_000_000.0
    }
}
