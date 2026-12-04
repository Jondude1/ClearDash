package com.jondude1.cleardash.data

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The one place every data source writes to and every screen reads from.
 * Sources run while at least one client (car session, phone screen, service) holds it.
 */
object DataHub {
    private const val TAG = "DataHub"
    lateinit var app: Context
        private set

    private val _state = MutableStateFlow(VehicleState())
    val state: StateFlow<VehicleState> = _state

    private val _alerts = MutableSharedFlow<CarAlert>(extraBufferCapacity = 16)
    val alerts: SharedFlow<CarAlert> = _alerts

    private var refs = 0
    private var scope: CoroutineScope? = null
    private var location: LocationSource? = null
    private var tpms: TpmsSource? = null
    private var accel: AccelSource? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun update(f: (VehicleState) -> VehicleState) = _state.update(f)

    fun emitAlert(a: CarAlert) {
        _alerts.tryEmit(a)
    }

    @Synchronized
    fun acquire() {
        refs++
        if (refs == 1) startAll()
    }

    @Synchronized
    fun release() {
        refs = (refs - 1).coerceAtLeast(0)
        if (refs == 0) stopAll()
    }

    val isRunning: Boolean get() = refs > 0

    /**
     * Hold-counted foreground-service control. Android Auto hosts can create
     * a new session before destroying the old one during reconnects; the old
     * session's stop must not kill the service the new session just started
     * (2026-11-30: exactly that race — or a blocked background FGS start —
     * left the companion dead for a whole drive). The service stops only
     * when the last hold is released.
     */
    private var serviceHolds = 0

    /** Start the foreground service so data keeps flowing with the phone screen off. */
    @Synchronized
    fun startService(context: Context) {
        serviceHolds++
        try {
            ContextCompat.startForegroundService(context, Intent(context, DataService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "Could not start foreground service: ${e.message}")
        }
    }

    @Synchronized
    fun stopService(context: Context) {
        serviceHolds = (serviceHolds - 1).coerceAtLeast(0)
        if (serviceHolds > 0) return
        context.stopService(Intent(context, DataService::class.java))
    }

    private fun startAll() {
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s
        update { it.copy(running = true) }

        // v4.1 (Fix 4): the in-app GPS toggle. OFF means no location updates
        // at all and no stale fix in state — the companion's context then
        // says "location unavailable" honestly.
        location = LocationSource(app).also { if (Prefs.gpsEnabled) it.start() }
        accel = AccelSource(app).also { it.start() }
        tpms = TpmsSource(app).also { it.startBackground() }
        MediaSource.start(app)
        s.launch { SpeedLimitSource.run() }
        s.launch { ObdSource(app).run() }
        s.launch { AlertEngine.run() }
        s.launch {
            // Once per start: if the VePEAK or any wheel is still unconfigured, run the
            // check → select → verify auto-selector in the background, then re-arm the
            // filtered tire scan it borrowed the radio from.
            delay(3_000)
            if (AutoSelector.needsSetup()) {
                AutoSelector.scanAndSelect(app, 45_000)
                tpms?.stopBackground()
                tpms?.startBackground()
            }
        }
        s.launch {
            // Re-arm the tire scan filters when sensors are assigned or changed.
            var lastIds = Wheel.entries.map { Prefs.tireId(it) }
            var lastGpsEnabled = Prefs.gpsEnabled
            Prefs.version.collect {
                val ids = Wheel.entries.map { w -> Prefs.tireId(w) }
                if (ids != lastIds) {
                    lastIds = ids
                    tpms?.stopBackground()
                    tpms?.startBackground()
                    update { st -> st.copy(tires = st.tires.filterKeys { w -> Prefs.tireId(w) != null }) }
                }
                // v4.1 (Fix 4): GPS toggle flips live, mid-drive.
                val gpsOn = Prefs.gpsEnabled
                if (gpsOn != lastGpsEnabled) {
                    lastGpsEnabled = gpsOn
                    if (gpsOn) {
                        if (location == null) location = LocationSource(app)
                        location?.start()
                    } else {
                        location?.stop()
                        update { st ->
                            st.copy(
                                gpsOk = false,
                                gpsFixAt = 0L,
                                lat = null,
                                lon = null,
                                headingDeg = null,
                                speedMph = null,
                                speedLimitMph = null,
                                speedLimitWayId = null,
                                roadName = null,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun stopAll() {
        location?.stop(); location = null
        accel?.stop(); accel = null
        tpms?.stopBackground(); tpms = null
        MediaSource.stop()
        scope?.cancel(); scope = null
        update {
            it.copy(
                running = false,
                gpsOk = false,
                speedMph = null,
                obd = it.obd.copy(connected = false, status = "Stopped"),
                tpmsScanning = false,
            )
        }
    }
}
