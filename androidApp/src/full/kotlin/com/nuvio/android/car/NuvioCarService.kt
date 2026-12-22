package com.nuvio.android.car

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.activity.OnBackPressedCallback
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.hardware.CarHardwareManager
import androidx.car.app.hardware.common.CarValue
import androidx.car.app.hardware.common.OnCarDataAvailableListener
import androidx.car.app.hardware.info.Speed
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

private const val TAG = "NuvioCar"
private const val MOVING_MPS = 1.5f
private const val CAR_SPEED = "com.google.android.gms.permission.CAR_SPEED"

class NuvioCarService : CarAppService() {
    // ponytail: personal sideload, so any host may bind; a Play release would use the allowlist
    override fun createHostValidator() = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession(): Session = NuvioCarSession()
}

/** The picture is covered while the car moves; sound carries on. */
class NuvioCarSession : Session() {
    private var stage: CarStage? = null
    private var screen: NuvioCarScreen? = null
    private var carSpeed = 0f
    private var gpsSpeed = 0f
    private var gpsOn = false
    private var carSpeedOn = false
    private var wasMoving = false

    private val gps = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (location.hasSpeed()) {
                gpsSpeed = location.speed
                update()
            }
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }
    private val carSpeedListener = OnCarDataAvailableListener<Speed> { speed ->
        // Head units fill in the raw speed, the dashboard speed, or both.
        val known = listOf(speed.rawSpeedMetersPerSecond, speed.displaySpeedMetersPerSecond)
            .filter { it.status == CarValue.STATUS_SUCCESS }
            .mapNotNull { v -> v.value?.let { kotlin.math.abs(it) } }
        if (known.isNotEmpty()) {
            carSpeed = known.max()
            update()
        }
    }

    override fun onCreateScreen(intent: Intent): Screen {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return NuvioOldPhoneScreen(carContext)
        val stage = CarStage(carContext)
        this.stage = stage
        val screen = NuvioCarScreen(
            carContext,
            moving = { moving() },
            back = stage::back,
            playPause = ::playPause,
            type = {
                carContext.getCarService(ScreenManager::class.java).push(NuvioTypeScreen(carContext, stage::type))
            },
        )
        this.screen = screen
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(object : SurfaceCallback {
            override fun onSurfaceAvailable(container: SurfaceContainer) {
                val surface = container.surface ?: return
                stage.show(
                    surface, container.width, container.height,
                    // Never wider than 700 dp: the tablet layout's side menu does not scroll and is cut off on a short car screen.
                    maxOf(container.dpi, container.width * 160 / 700))
                watchSpeed()
            }
            override fun onSurfaceDestroyed(container: SurfaceContainer) = stage.detach()
            override fun onClick(x: Float, y: Float) = stage.tap(x, y)
            override fun onScroll(distanceX: Float, distanceY: Float) = stage.drag(distanceX, distanceY)
            override fun onFling(velocityX: Float, velocityY: Float) = stage.fling(velocityX, velocityY)
        })
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = watchSpeed()
            override fun onDestroy(owner: LifecycleOwner) {
                stopSpeed()
                stage.release()
            }
        })
        if (!granted(android.Manifest.permission.ACCESS_FINE_LOCATION) || !granted(CAR_SPEED)) {
            carContext.requestPermissions(listOf(android.Manifest.permission.ACCESS_FINE_LOCATION, CAR_SPEED)) { _, _ ->
                watchSpeed()
                // Android grants car speed without a dialog, but only once location is already allowed.
                if (granted(android.Manifest.permission.ACCESS_FINE_LOCATION) && !granted(CAR_SPEED)) {
                    carContext.requestPermissions(listOf(CAR_SPEED)) { _, _ -> watchSpeed() }
                }
            }
        }
        update()
        return screen
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(carContext, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun watchSpeed() {
        if (!gpsOn && granted(android.Manifest.permission.ACCESS_FINE_LOCATION)) {
            try {
                carContext.applicationContext.getSystemService(LocationManager::class.java)
                    .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gps, Looper.getMainLooper())
                gpsOn = true
            } catch (e: RuntimeException) {
                Log.w(TAG, "gps", e)
            }
        }
        if (!carSpeedOn && granted(CAR_SPEED)) {
            try {
                carContext.getCarService(CarHardwareManager::class.java).carInfo
                    .addSpeedListener(ContextCompat.getMainExecutor(carContext), carSpeedListener)
                carSpeedOn = true
            } catch (e: RuntimeException) {
                Log.w(TAG, "car speed", e)
            }
        }
        update()
    }

    private fun stopSpeed() {
        if (gpsOn) carContext.applicationContext.getSystemService(LocationManager::class.java).removeUpdates(gps)
        if (carSpeedOn) {
            try {
                carContext.getCarService(CarHardwareManager::class.java).carInfo.removeSpeedListener(carSpeedListener)
            } catch (e: RuntimeException) {
                Log.w(TAG, "car speed", e)
            }
        }
        gpsOn = false
        carSpeedOn = false
    }

    private fun moving() = carSpeed > MOVING_MPS || gpsSpeed > MOVING_MPS

    private fun update() {
        stage?.block(
            when {
                !gpsOn && !carSpeedOn ->
                    "Allow location for Nuvio on the phone.\nIt is needed to hide the picture while driving."
                moving() -> "Picture off while the car is moving.\nPlay / Pause still works."
                else -> null
            }
        )
        if (moving() != wasMoving) {
            wasMoving = !wasMoving
            // Only Play / Pause is offered while driving.
            if (wasMoving) carContext.getCarService(ScreenManager::class.java).popToRoot()
            screen?.invalidate()
        }
    }

    private fun playPause() {
        val audio = carContext.getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }
}

private class NuvioCarScreen(
    context: CarContext,
    private val moving: () -> Boolean,
    private val back: () -> Unit,
    private val playPause: () -> Unit,
    private val type: () -> Unit,
) : Screen(context) {
    init {
        carContext.onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
    }

    private fun action(title: String, run: () -> Unit) =
        Action.Builder().setTitle(title).setOnClickListener { run() }.build()

    // Never call navigationStarted(): it takes the instrument cluster from Maps.
    override fun onGetTemplate(): Template = NavigationTemplate.Builder()
        .setActionStrip(
            ActionStrip.Builder()
                .apply {
                    if (!moving()) {
                        addAction(action("Back", back))
                        addAction(action("Type", type))
                    }
                }
                .addAction(action("Play / Pause", playPause))
                .build()
        )
        .build()
}

/** The car keyboard, for whichever text field was last tapped in the app. */
private class NuvioTypeScreen(context: CarContext, private val submit: (String) -> Unit) : Screen(context) {
    override fun onGetTemplate(): Template = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
        override fun onSearchSubmitted(searchText: String) {
            if (searchText.isNotBlank()) submit(searchText.trim())
            screenManager.pop()
        }
    })
        .setHeaderAction(Action.BACK)
        .setSearchHint("Type into the selected box")
        .setShowKeyboardByDefault(true)
        .build()
}

private class NuvioOldPhoneScreen(context: CarContext) : Screen(context) {
    override fun onGetTemplate(): Template = MessageTemplate.Builder("Nuvio on Android Auto needs Android 10 or newer.")
        .setTitle("Nuvio")
        .build()
}
