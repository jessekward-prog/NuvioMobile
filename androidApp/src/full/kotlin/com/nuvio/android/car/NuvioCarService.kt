package com.nuvio.android.car

import com.nuvio.android.R
import androidx.core.graphics.drawable.IconCompat
import androidx.car.app.model.Row
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.CarIcon
import android.graphics.Rect
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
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
private const val CAR_SPEED = "com.google.android.gms.permission.CAR_SPEED"

class NuvioCarService : CarAppService() {
    // ponytail: personal sideload, so any host may bind; a Play release would use the allowlist
    override fun createHostValidator() = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession(): Session = NuvioCarSession()
}

/** The picture stays up while the car moves. Location is still required. */
class NuvioCarSession : Session() {
    private var stage: CarStage? = null
    private var gpsOn = false
    private var carSpeedOn = false

    private val gps = object : LocationListener {
        override fun onLocationChanged(location: Location) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }
    private val carSpeedListener = OnCarDataAvailableListener<Speed> { }

    override fun onCreateScreen(intent: Intent): Screen {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return NuvioOldPhoneScreen(carContext)
        val stage = CarStage(carContext)
        this.stage = stage
        val type = {
            val screens = carContext.getCarService(ScreenManager::class.java)
            if (screens.top !is NuvioTypeScreen) screens.push(NuvioTypeScreen(carContext, stage::type))
        }
        stage.onType = type
        val screen = NuvioCarScreen(carContext, back = stage::back, playPause = ::playPause, type = type)
        // Coming back from split screen, Android Auto mixes old and new areas and can end on an old one, then
        // sends nothing at the next split either. A redraw makes it send the right one.
        val main = Handler(Looper.getMainLooper())
        val recheck = Runnable { screen.invalidate() }
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(object : SurfaceCallback {
            override fun onSurfaceAvailable(container: SurfaceContainer) {
                val surface = container.surface ?: return
                stage.show(
                    surface, container.width, container.height,
                    // 1400 dp across: small text and posters, so more fits without scrolling.
                    maxOf(120, container.width * 160 / 1400),
                    container.dpi)
                watchSpeed()
            }
            override fun onSurfaceDestroyed(container: SurfaceContainer) = stage.detach()
            override fun onStableAreaChanged(area: Rect) {
                stage.inset(area)
                main.removeCallbacks(recheck)
                main.postDelayed(recheck, 300)
            }
            override fun onClick(x: Float, y: Float) = stage.tap(x, y)
            // Two quick taps arrive as one zoom of exactly 2x, with no click for either of them.
            override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
                if (scaleFactor == 2f && focusX >= 0 && focusY >= 0) stage.tap(focusX, focusY)
            }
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

    private fun update() {
        stage?.block(
            if (!gpsOn && !carSpeedOn) "Turn location on and allow it for Nuvio."
            else null
        )
    }

    private fun playPause() {
        val audio = carContext.getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }
}

private class NuvioCarScreen(
    context: CarContext,
    private val back: () -> Unit,
    private val playPause: () -> Unit,
    private val type: () -> Unit,
) : Screen(context) {
    init {
        carContext.onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = back()
        })
    }

    // Never call navigationStarted(): it takes the instrument cluster from Maps.
    // One icon: the host draws the strip over the page, so everything else lives in the menu.
    override fun onGetTemplate(): Template {
        val action = icon(R.drawable.ic_menu) { screenManager.push(NuvioMenuScreen(carContext, back, playPause, type)) }
        return NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(action).build())
            // PAN has to be offered or the host keeps scroll gestures to itself.
            .setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
            .build()
    }

    private fun icon(drawable: Int, run: () -> Unit) = Action.Builder()
        .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, drawable)).build())
        .setOnClickListener { run() }
        .build()
}

private class NuvioMenuScreen(
    context: CarContext,
    private val back: () -> Unit,
    private val playPause: () -> Unit,
    private val type: () -> Unit,
) : Screen(context) {
    private fun row(title: String, run: () -> Unit) = Row.Builder().setTitle(title).setOnClickListener {
        screenManager.pop()
        run()
    }.build()

    override fun onGetTemplate(): Template = ListTemplate.Builder()
        .setSingleList(
            ItemList.Builder()
                .addItem(row("Back", back))
                .addItem(row("Play / Pause", playPause))
                .addItem(row("Type", type))
                .build()
        )
        .setTitle("Nuvio")
        .setHeaderAction(Action.BACK)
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
