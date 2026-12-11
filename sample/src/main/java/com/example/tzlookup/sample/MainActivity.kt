package com.example.tzlookup.sample

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.tzlookup.DstTransitionInfo
import com.example.tzlookup.TimezoneSuggestion
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.system.measureNanoTime

class MainActivity : AppCompatActivity() {

    private data class LocationInput(
        val lat: Double,
        val lon: Double,
        val provider: String,
        val accuracyMeters: Float? = null,
        val gnssTimeMs: Long? = null,
        val elapsedRealtimeNanos: Long? = null
    )

    private data class LocationState(
        val input: LocationInput,
        val zone: ZoneId,
        val suggestions: List<TimezoneSuggestion>,
        val searchRadiusMeters: Double,
        val dstInfo: DstTransitionInfo,
        val lookupMs: Double
    )

    private val locationFlow = MutableSharedFlow<LocationInput>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var currentState: LocationState? = null
    private var dstTriggerJob: Job? = null
    private var isLocationRegistered = false

    private val timeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    private lateinit var etLat: EditText
    private lateinit var etLon: EditText
    private lateinit var cbDstTrigger: CheckBox
    private lateinit var worldMapView: WorldMapView
    private lateinit var tvResult: TextView
    private lateinit var tvUpcomingDst: TextView

    private var locationManager: LocationManager? = null

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            emitAndroidLocation(loc)
        }

        override fun onProviderEnabled(provider: String) {
            requestImmediateFix()
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val locationModeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (hasLocationPermission()) {
                startLocationUpdates(forceImmediateFix = true)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        ) {
            startLocationUpdates(forceImmediateFix = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootScroll = findViewById<ScrollView>(R.id.rootScroll)
        val basePad = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                basePad + bars.left,
                basePad + bars.top,
                basePad + bars.right,
                basePad + bars.bottom
            )
            insets
        }

        etLat = findViewById(R.id.etLat)
        etLon = findViewById(R.id.etLon)
        cbDstTrigger = findViewById(R.id.cbDstTrigger)
        worldMapView = findViewById(R.id.worldMapView)
        tvResult = findViewById(R.id.tvResult)
        tvUpcomingDst = findViewById(R.id.tvUpcomingDst)
        locationManager = getSystemService(LOCATION_SERVICE) as? LocationManager

        val filter = IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                addAction(LocationManager.MODE_CHANGED_ACTION)
            }
        }
        ContextCompat.registerReceiver(this, locationModeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        val finder = (application as SampleApp).timezoneFinder

        worldMapView.onMapTapped = { lat, lon ->
            injectPreset(lat, lon, "map")
        }

        findViewById<Button>(R.id.btnInject).setOnClickListener {
            val lat = etLat.text.toString().toDoubleOrNull()
            val lon = etLon.text.toString().toDoubleOrNull()
            if (lat == null || lon == null) {
                Toast.makeText(this, "Please enter valid Latitude & Longitude", Toast.LENGTH_SHORT).show()
            } else {
                worldMapView.setLocation(lat, lon)
                locationFlow.tryEmit(
                    LocationInput(
                        lat = lat,
                        lon = lon,
                        provider = "manual",
                        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                    )
                )
            }
        }

        cbDstTrigger.setOnCheckedChangeListener { _, isChecked ->
            val zone = currentState?.zone
            if (isChecked && zone != null) {
                startDstTrigger(finder, zone)
            } else {
                dstTriggerJob?.cancel()
                dstTriggerJob = null
            }
            renderClock()
        }

        findViewById<Button>(R.id.btnUpcomingDst).setOnClickListener {
            lifecycleScope.launch {
                val list = finder.getUpcomingDstTransitions(withinDays = 30L)
                tvUpcomingDst.visibility = View.VISIBLE
                tvUpcomingDst.text = if (list.isEmpty()) {
                    "No DST transitions scheduled in the next 30 days."
                } else {
                    buildString {
                        appendLine("Upcoming DST transitions in next 30 days (${list.size}):")
                        list.take(15).forEach { item ->
                            val atUtc = ZonedDateTime.ofInstant(item.nextTransitionAt, ZoneOffset.UTC)
                            appendLine("• ${item.zoneId.id}: ${item.offsetBefore} -> ${item.offsetAfter} (${atUtc.format(timeFormatter)} UTC)")
                        }
                        if (list.size > 15) append("... and ${list.size - 15} more")
                    }
                }
            }
        }

        // 1 preset per continent
        findViewById<Button>(R.id.btnAsia).setOnClickListener { injectPreset(35.6762, 139.6503) }          // Tokyo
        findViewById<Button>(R.id.btnEurope).setOnClickListener { injectPreset(51.5074, -0.1278) }         // London
        findViewById<Button>(R.id.btnNorthAmerica).setOnClickListener { injectPreset(40.7128, -74.0060) }  // New York
        findViewById<Button>(R.id.btnSouthAmerica).setOnClickListener { injectPreset(-23.5505, -46.6333) } // Sao Paulo
        findViewById<Button>(R.id.btnAfrica).setOnClickListener { injectPreset(30.0444, 31.2357) }         // Cairo
        findViewById<Button>(R.id.btnOceania).setOnClickListener { injectPreset(-33.8688, 151.2093) }      // Sydney

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locationFlow.collectLatest { input ->
                        val radiusMeters = input.accuracyMeters?.toDouble()?.coerceAtLeast(100.0) ?: 100.0
                        var suggestions: List<TimezoneSuggestion> = emptyList()
                        val elapsedNs = measureNanoTime {
                            suggestions = finder.suggestTimezones(input.lat, input.lon, radiusMeters = radiusMeters)
                        }
                        val zone = suggestions.first().zoneId
                        val dstInfo = finder.getDstInfo(zone)
                        currentState = LocationState(
                            input = input,
                            zone = zone,
                            suggestions = suggestions,
                            searchRadiusMeters = radiusMeters,
                            dstInfo = dstInfo,
                            lookupMs = elapsedNs / 1_000_000.0
                        )
                        worldMapView.setLocation(input.lat, input.lon)
                        tvResult.visibility = View.VISIBLE
                        renderClock()

                        if (cbDstTrigger.isChecked) {
                            startDstTrigger(finder, zone)
                        } else {
                            dstTriggerJob?.cancel()
                        }
                    }
                }

                launch {
                    while (isActive) {
                        renderClock()
                        delay(1000L)
                    }
                }
            }
        }

        requestOrStartLocation()
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission()) {
            startLocationUpdates(forceImmediateFix = currentState == null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(locationModeReceiver) }
        locationManager?.removeUpdates(gpsListener)
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun requestOrStartLocation() {
        if (hasLocationPermission()) {
            startLocationUpdates(forceImmediateFix = true)
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates(forceImmediateFix: Boolean = false) {
        val lm = locationManager ?: return
        if (!isLocationRegistered) {
            // Đăng ký luôn các provider (kể cả khi Location đang tắt) để tự nhận ngay khi user bật Location
            runCatching {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
            }
            runCatching {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, gpsListener, Looper.getMainLooper())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
                }
            }
            isLocationRegistered = true
        }
        if (forceImmediateFix) {
            requestImmediateFix()
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestImmediateFix() {
        val lm = locationManager ?: return
        if (!hasLocationPermission()) return

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }

        // 1. Lấy nhanh lastKnownLocation mới nhất nếu có
        var bestLast: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (bestLast == null || loc.elapsedRealtimeNanos > bestLast.elapsedRealtimeNanos) {
                bestLast = loc
            }
        }
        if (bestLast != null) {
            emitAndroidLocation(bestLast)
        }

        // 2. Chủ động kích hoạt lấy fix mới ngay trên Android 11+ (API 30+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val activeProviders = listOfNotNull(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null,
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            )
            for (p in activeProviders) {
                if (runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) {
                    runCatching {
                        lm.getCurrentLocation(p, null, ContextCompat.getMainExecutor(this)) { loc ->
                            if (loc != null) emitAndroidLocation(loc)
                        }
                    }
                }
            }
        }
    }

    private fun emitAndroidLocation(loc: Location) {
        runOnUiThread {
            etLat.setText(loc.latitude.toString())
            etLon.setText(loc.longitude.toString())
            worldMapView.setLocation(loc.latitude, loc.longitude)
        }
        locationFlow.tryEmit(
            LocationInput(
                lat = loc.latitude,
                lon = loc.longitude,
                provider = loc.provider ?: "gps",
                accuracyMeters = if (loc.hasAccuracy()) loc.accuracy else null,
                gnssTimeMs = if (loc.time > 0L) loc.time else null,
                elapsedRealtimeNanos = loc.elapsedRealtimeNanos
            )
        )
    }

    private fun startDstTrigger(finder: com.example.tzlookup.FastTimezoneFinder, zone: ZoneId) {
        dstTriggerJob?.cancel()
        dstTriggerJob = lifecycleScope.launch {
            finder.observeDstTrigger(zone).collect { event ->
                Toast.makeText(
                    this@MainActivity,
                    "DST Trigger: ${event.zoneId.id} shifted ${event.offsetBefore} -> ${event.offsetAfter}",
                    Toast.LENGTH_LONG
                ).show()
                currentState = currentState?.copy(dstInfo = finder.getDstInfo(zone))
                renderClock()
            }
        }
    }

    private fun injectPreset(lat: Double, lon: Double, provider: String = "preset") {
        etLat.setText(lat.toString())
        etLon.setText(lon.toString())
        worldMapView.setLocation(lat, lon)
        locationFlow.tryEmit(
            LocationInput(
                lat = lat,
                lon = lon,
                provider = provider,
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            )
        )
    }

    private fun renderClock() {
        val state = currentState ?: return
        val input = state.input
        val now = Instant.now()
        val utcNow = ZonedDateTime.ofInstant(now, ZoneOffset.UTC)
        val localNow = ZonedDateTime.ofInstant(now, state.zone)
        val offsetStr = localNow.offset.id.let { if (it == "Z") "+00:00" else it }
        val dst = state.dstInfo

        val runtime = Runtime.getRuntime()
        val javaHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)

        val accText = input.accuracyMeters?.let { "±${"%.1f".format(it)} m" } ?: "N/A (${input.provider})"
        val gnssText = input.gnssTimeMs?.let { ms ->
            val gnssUtc = ZonedDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC)
            "${gnssUtc.format(timeFormatter)} UTC"
        } ?: "N/A (${input.provider})"
        val elapsedText = input.elapsedRealtimeNanos?.let { fixNanos ->
            val ageSec = ((SystemClock.elapsedRealtimeNanos() - fixNanos).coerceAtLeast(0L)) / 1_000_000_000.0
            val bootSec = fixNanos / 1_000_000_000.0
            "${"%.1f".format(ageSec)}s ago (boot +${"%.1f".format(bootSec)}s)"
        } ?: "N/A"

        tvResult.text = buildString {
            appendLine("Location   : ${input.lat}, ${input.lon} (${input.provider})")
            appendLine("Accuracy   : $accText")
            appendLine("GNSS Time  : $gnssText")
            appendLine("Elapsed    : $elapsedText")
            appendLine("Zone       : ${state.zone.id} (UTC$offsetStr)")
            if (state.suggestions.size <= 1) {
                appendLine("Confidence : Certain (1 zone within ${"%.0f".format(state.searchRadiusMeters)}m)")
            } else {
                val listStr = state.suggestions.joinToString(", ") { s ->
                    if (s.isExactMatch) "${s.zoneName} (exact)" else "${s.zoneName} (${"%.0f".format(s.distanceMeters)}m)"
                }
                appendLine("Suggestions: ${state.suggestions.size} near border -> $listStr")
            }
            appendLine("UTC Time   : ${utcNow.format(timeFormatter)} UTC")
            appendLine("Local Time : ${localNow.format(timeFormatter)}")
            appendLine("DST Status : ${if (dst.isCurrentlyDst) "Daylight Saving Active" else "Standard Time"}")
            appendLine("Trigger    : ${if (cbDstTrigger.isChecked) "Enabled" else "Disabled"}")
            if (dst.nextTransitionAt != null) {
                val nextUtc = ZonedDateTime.ofInstant(dst.nextTransitionAt, ZoneOffset.UTC)
                appendLine("Next Jump  : ${dst.offsetBefore} -> ${dst.offsetAfter} (${dst.shiftMinutes}m)")
                appendLine("Jump At    : ${nextUtc.format(timeFormatter)} UTC")
            } else {
                appendLine("Next Jump  : No DST observed")
            }
            appendLine("Lookup     : ${"%.3f".format(state.lookupMs)} ms")
            append("RAM Used   : Java ${"%.2f".format(javaHeapMb)} MB | Native ${"%.2f".format(nativeHeapMb)} MB")
        }
    }
}
