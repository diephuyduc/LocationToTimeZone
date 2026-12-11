package com.example.tzlookup

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

data class DstTransitionInfo(
    val zoneId: ZoneId,
    val isCurrentlyDst: Boolean,
    val nextTransitionAt: Instant?,
    val offsetBefore: ZoneOffset?,
    val offsetAfter: ZoneOffset?,
    val shiftMinutes: Int
) {
    val hasUpcomingTransition: Boolean get() = nextTransitionAt != null
}

data class DstTriggerEvent(
    val zoneId: ZoneId,
    val triggeredAt: Instant,
    val offsetBefore: ZoneOffset,
    val offsetAfter: ZoneOffset,
    val shiftMinutes: Int
)

data class TimezoneSuggestion(
    val zoneId: ZoneId,
    val zoneName: String,
    val isExactMatch: Boolean,
    val distanceMeters: Double
)
