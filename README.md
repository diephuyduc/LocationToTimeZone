# LocationToTimeZone (`tzlookup`)

A **100% offline** Android / Kotlin library for resolving IANA timezones (`ZoneId`) from `(lat, lon)` coordinates with zero native `.so` dependencies, border-jitter suggestion support, and Daylight Saving Time (DST) triggers.

## Features

- **Offline IANA Lookup:** Resolves any `(lat, lon)` coordinate to a `ZoneId` or IANA string (`getTimezone`, `getTimezoneId`, `getTimezoneSync`) across 444 global zones, including oceans (`Etc/GMT±X`) and enclaves (e.g., Vatican City inside Rome).
- **Border / GPS-Jitter Suggestions (`suggestTimezones`):** Searches within a configurable radius (default `100.0 m`) and returns candidate zones sorted by distance, helping apps avoid timezone flip-flopping near borders.
- **Fast & Memory-Safe Architecture:**
  - Zero-copy `MappedByteBuffer` access to `timezone.tzx` (`4.88 MB` at `0.001°` ≈ 111 m tolerance), with automatic one-time extraction to `filesDir` if `noCompress += "tzx"` is omitted.
  - 3-tier spatial lookup: `5°×5°` Block Directory (`2,592` blocks) → `0.5°×0.5°` Sub-grid → `Y-Stripes` + primitive `IntArray` ray casting.
  - Per-block streaming `XZ (LZMA2)` decompression cached in `LruCache(6)` with striped mutexes.
- **DST Info & Trigger:** Query current DST status, upcoming global transitions (`getUpcomingDstTransitions`), and subscribe to exact transition instants via Coroutine `Flow` (`observeDstTrigger`).
- **Legacy Android Compatibility:** Maps newer IANA IDs (e.g., `America/Coyhaique`, `Europe/Kyiv`) to supported `ZoneId` aliases on older Android devices while keeping `getTimezoneId()` up to date (`2026f`).

## Project Structure

- `tzlookup/` — Android library module (`com.example.tzlookup`).
- `sample/` — `TZLook` sample app (GPS/Fused/Network updates, GNSS signal strength, accuracy, elapsed time, world map dot, continent presets, DST trigger).
- `scripts/update_and_build.py` — Python script to download the latest boundary release and build `timezone.tzx`.
- `.github/workflows/build-release.yml` — GitHub Actions workflow to update data, run unit tests, and publish `tzlookup-release.aar`.

## Installation

### Option 1: Build `.aar` Locally
Run from the project root (`gradlew` on Windows):
```bash
./gradlew :tzlookup:assembleRelease
```
Copy `tzlookup/build/outputs/aar/tzlookup-release.aar` into your app's `app/libs/` directory and add the required dependencies:

```kotlin
android {
    androidResources {
        noCompress += "tzx" // Recommended for zero-copy mmap directly from APK
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true // Required if minSdk < 26
    }
}

dependencies {
    implementation(files("libs/tzlookup-release.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.tukaani:xz:1.10")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.2")
}
```

### Option 2: MavenLocal or JitPack
- **Local:** `./gradlew :tzlookup:publishToMavenLocal`
- **JitPack:** Push to GitHub, create a release tag (e.g., `v1.0.0`), and add the JitPack dependency.

## Usage

```kotlin
// Initialize once (keep as a singleton in Application)
val finder = FastTimezoneFinder(applicationContext)

// Optional background warm-up
lifecycleScope.launch { finder.warmUp() }

// 1. Standard lookup (Coroutines)
val zone: ZoneId = finder.getTimezone(lat, lon)
val zoneId: String = finder.getTimezoneId(lat, lon) // Exact 2026f IANA string

// 2. Border / GPS-jitter suggestions (default radiusMeters = 100.0)
// You can pass location.accuracy.toDouble().coerceAtLeast(100.0)
val suggestions = finder.suggestTimezones(lat, lon, radiusMeters = 100.0)
if (suggestions.size == 1) {
    // Unambiguous: no other timezone border within radius
    val confirmed = suggestions.first().zoneId
} else {
    // Near a border: suggestions[0] is the exact match, followed by nearby zones sorted by distanceMeters
}

// 3. Synchronous lookup (call off the main thread)
val syncZone: ZoneId = finder.getTimezoneSync(lat, lon)
val syncSuggestions = finder.suggestTimezonesSync(lat, lon, radiusMeters = 100.0)

// 4. DST info & transition trigger
val dstInfo = finder.getDstInfo(zone)
val upcoming = finder.getUpcomingDstTransitions(withinDays = 30)
finder.observeDstTrigger(zone).collect { event ->
    // Fired at the exact DST transition instant
}

// 5. Release block cache under memory pressure
override fun onTrimMemory(level: Int) {
    if (level >= TRIM_MEMORY_RUNNING_LOW) finder.clearMemoryCache()
}
```

## Updating Timezone Data

Run from a terminal in the project root:
```bash
pip install shapely pillow
python scripts/update_and_build.py
```

Configure border simplification with `--tolerance` (in degrees):
- `--tolerance 0.001` *(default)*: ~111 m max border tolerance, **~4.88 MB** `timezone.tzx`.
- `--tolerance 0.0001`: ~11 m max border tolerance, **~12–15 MB**.
- `--tolerance 0.0`: Full lossless polygons, **~26.2 MB**.

## References & Sources

- **Timezone Boundary Data:** [evansiroky/timezone-boundary-builder](https://github.com/evansiroky/timezone-boundary-builder) (OpenStreetMap boundaries, ODbL)
- **Time Zone Database:** [IANA Time Zone Database](https://www.iana.org/time-zones)
- **XZ / LZMA2 Compression:** [XZ for Java (Tukaani)](https://tukaani.org/xz/java.html)
- **Inspiration / Prior Art:** [dustin-johnson/timezonemap](https://github.com/dustin-johnson/timezonemap)

## License

- Library source code: **MIT License** (`LICENSE`).
- Timezone boundary data: **ODbL** (OpenStreetMap / `evansiroky/timezone-boundary-builder`).