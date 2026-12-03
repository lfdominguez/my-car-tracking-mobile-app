package com.domivega.gps_car.car

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.domivega.gps_car.ForegroundTrackingService
import com.domivega.gps_car.data.AndroidCarMetricSource
import com.domivega.gps_car.data.queue.UploadStatusDataSource
import com.domivega.gps_car.fuel.FuelClass
import com.domivega.gps_car.fuel.FuelTypePreset
import com.domivega.gps_car.settings.AppSettings
import com.domivega.gps_car.startForegroundServiceCompat
import com.domivega.gps_car.ui.dashboardStates
import com.domivega.gps_car.ui.state.DashboardState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Android Auto entry point. Registered as a navigation app only because that category
 * is the one that gets a raw Surface; it never shows a map or a route.
 */
class CockpitCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = CockpitScreen(carContext)
    }
}

private class CockpitScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
    private val renderer = CockpitRenderer()
    private val trip = TripAccumulator()
    private val settings = AppSettings(carContext)
    private val trackingPrefs: SharedPreferences =
        carContext.getSharedPreferences("tracking_prefs", Context.MODE_PRIVATE)
    private var tracking = isTrackingNow()
    private var surface: SurfaceContainer? = null
    private var scope: CoroutineScope? = null
    private lateinit var states: StateFlow<DashboardState>

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != ForegroundTrackingService.KEY_TRACKING_ID) return@OnSharedPreferenceChangeListener
        val now = isTrackingNow()
        if (now && !tracking) trip.reset()
        if (now != tracking) {
            tracking = now
            invalidate() // swap Start/Stop in the action strip
        }
    }

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(container: SurfaceContainer) {
            surface = container
            render()
        }

        override fun onSurfaceDestroyed(container: SurfaceContainer) {
            surface = null
        }
    }

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) {
        trackingPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
        val s = MainScope()
        scope = s
        states = dashboardStates(AndroidCarMetricSource())
            .stateIn(s, SharingStarted.Eagerly, DashboardState())
        s.launch {
            while (isActive) {
                // ponytail: trip totals only accumulate while this screen lives, so a phone
                // plugged in mid-trip counts from then on; move into the service if that matters.
                if (tracking) {
                    val st = states.value
                    trip.tick(
                        nowMs = System.currentTimeMillis(),
                        speedKmh = st.speed?.value,
                        fuelLph = CockpitPresenter.effectiveFuelLph(st, fuelClass()),
                        packKw = st.hvPackKw,
                    )
                }
                render()
                delay(FRAME_MS)
            }
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        scope?.cancel()
        scope = null
        trackingPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
    }

    override fun onGetTemplate(): Template {
        val toggle = Action.Builder()
            .setTitle(if (tracking) "Stop trip" else "Start trip")
            .setOnClickListener {
                carContext.startForegroundServiceCompat(
                    if (tracking) ForegroundTrackingService.ACTION_STOP else ForegroundTrackingService.ACTION_START,
                )
            }
            .build()
        return NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(toggle).build())
            .build()
    }

    private fun render() {
        val container = surface ?: return
        if (!::states.isInitialized) return
        val sf = container.surface ?: return
        val model = CockpitPresenter.present(
            state = states.value,
            fuelClass = fuelClass(),
            grade = FuelTypePreset.fromName(settings.fuelType),
            trip = trip,
            pendingUploads = UploadStatusDataSource.status.value.pendingUploadableCount,
        )
        val canvas = try {
            sf.lockCanvas(null)
        } catch (_: Exception) {
            return // surface went away between the callback and this frame
        } ?: return
        try {
            renderer.draw(canvas, container.width, container.height, model)
        } finally {
            sf.unlockCanvasAndPost(canvas)
        }
    }

    private fun fuelClass() = FuelClass.fromName(settings.fuelClass)

    private fun isTrackingNow() =
        trackingPrefs.getString(ForegroundTrackingService.KEY_TRACKING_ID, null) != null

    private companion object { const val FRAME_MS = 500L }
}
