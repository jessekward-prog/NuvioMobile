package com.nuvio.android.car

import com.nuvio.app.core.ui.CarScreenActive
import com.nuvio.app.core.ui.LocalCarScreen
import android.app.Application
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.annotation.RequiresApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.setViewTreeNavigationEventDispatcherOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nuvio.app.App
import com.nuvio.app.initNuvio

private const val TAG = "NuvioCar"
private const val MENU_BUTTON_DP = 64

/**
 * The phone app's screens, unchanged, in a window on a virtual display that draws into the car's
 * surface. While driving the surface is handed to a second display that only holds a black message,
 * so no window of the app (dialog, sheet, video) can reach the car's screen. Android will not let
 * us start our activity on such a display, hence the window instead.
 */
@RequiresApi(Build.VERSION_CODES.Q)
@OptIn(ExperimentalComposeUiApi::class)
class CarStage(private val context: Context) {
    private class Screen(val display: VirtualDisplay, val window: Presentation)

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var picture: Screen? = null
    private var cover: Screen? = null
    private var message: TextView? = null
    private var host: CarHost? = null
    private var surface: Surface? = null
    private var why: String? = null

    /** A text box was tapped: Android can't open its own keyboard on a virtual display. */
    var onType: (() -> Unit)? = null
    private var tapped = 0L

    // Compose starts text input again by itself (window focus, coming back to a page), so only a fresh tap counts.
    private fun askToType() {
        if (SystemClock.uptimeMillis() - tapped < 1000) main.post { onType?.invoke() }
    }

    private val firstTap = PlatformTextInputInterceptor { request, next ->
        askToType()
        next.startInputMethod(request)
    }
    private val tapWhileFocused = object : SoftwareKeyboardController {
        override fun show() = askToType()
        override fun hide() {}
    }

    // Posted: a surface takes one producer at a time, so the other display has to let go first.
    private val connect = Runnable { (if (why == null) picture else cover)?.display?.surface = surface }

    private fun route() {
        main.removeCallbacks(connect)
        (if (why == null) cover else picture)?.display?.surface = null
        main.postDelayed(connect, 100)
    }

    private fun screen(name: String, width: Int, height: Int, dpi: Int, theme: Int, content: (Context) -> View): Screen? {
        val created = app.getSystemService(DisplayManager::class.java).createVirtualDisplay(
            name, width, height, dpi, null, DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        ) ?: return null
        val window = Presentation(app.createDisplayContext(created.display), created.display, theme)
        return try {
            window.setContentView(content(window.context))
            window.show()
            Screen(created, window)
        } catch (e: RuntimeException) {
            Log.e(TAG, name, e)
            created.release()
            null
        }
    }

    private var pictureView: View? = null
    private val stable = Rect()
    private var newSurface = false
    private val settling = Runnable {}

    /** Keeps the page clear of the launcher rail and media card, which the surface runs under. */
    fun inset(area: Rect) {
        // Coming back from split screen, Android Auto sends the right area first, then the old one again,
        // and takes ten seconds to correct itself. So the first one after a new surface holds for a second.
        if (newSurface) {
            newSurface = false
            main.removeCallbacks(settling)
            main.postDelayed(settling, 1000)
        } else if (main.hasCallbacks(settling)) return
        stable.set(area)
        surfaceSize?.let { (width, height) -> fit(width, height) }
    }

    // Held to 16:9: car screens are often wider, so the spare width stays black. The car draws its
    // menu button over the top right, so the page gives up spare width there first and keeps its size.
    private fun fit(width: Int, height: Int) {
        surfaceSize = width to height
        val area = if (stable.isEmpty) Rect(0, 0, width, height) else stable
        val edge = width - area.right
        val spare = maxOf(0, width - height * 16 / 9)
        val right = maxOf(spare / 2, edge + MENU_BUTTON_DP * carDpi / 160)
            .coerceAtMost(spare - area.left)
            .coerceAtLeast(edge)
        pictureView?.setPadding(maxOf(area.left, spare - right), 0, right, maxOf(0, height - area.bottom))
    }

    private var surfaceSize: Pair<Int, Int>? = null
    private var carDpi = 160

    /** [dpi] is the page's own density, [carDpi] the car screen's, which its menu button is sized in. */
    fun show(surface: Surface, width: Int, height: Int, dpi: Int, carDpi: Int) {
        if (width <= 0 || height <= 0) return
        this.surface = surface
        this.carDpi = carDpi
        if (picture == null) {
            val covering = screen("nuvio-cover", width, height, dpi, android.R.style.Theme_Black_NoTitleBar) { c ->
                TextView(c).apply {
                    text = why
                    setTextColor(Color.WHITE)
                    textSize = 20f
                    gravity = Gravity.CENTER
                    setPadding(48, 0, 48, 0)
                    message = this
                }
            } ?: return
            cover = covering
            initNuvio(app as Application)
            val owners = CarHost()
            host = owners
            picture = screen("nuvio", width, height, dpi, com.nuvio.app.R.style.Theme_Nuvio) { c ->
                ComposeView(c).apply {
                    // Full screen: the action strip is one small icon drawn over the page, so no top margin.
                    pictureView = this
                    fit(width, height)
                    setContent {
                        CompositionLocalProvider(
                            LocalOnBackPressedDispatcherOwner provides owners,
                            LocalNavigationEventDispatcherOwner provides owners,
                            LocalActivityResultRegistryOwner provides owners,
                            LocalCarScreen provides true,
                            LocalSoftwareKeyboardController provides tapWhileFocused,
                        ) { InterceptPlatformTextInput(firstTap) { App() } }
                    }
                }
            }
            picture?.window?.window?.decorView?.apply {
                setViewTreeLifecycleOwner(owners)
                setViewTreeViewModelStoreOwner(owners)
                setViewTreeSavedStateRegistryOwner(owners)
                setViewTreeNavigationEventDispatcherOwner(owners)
            }
            CarScreenActive = true
        } else {
            listOfNotNull(picture, cover).forEach { it.display.resize(width, height, dpi) }
            fit(width, height)
        }
        newSurface = true
        route()
    }

    fun detach() {
        surface = null
        main.removeCallbacks(connect)
        picture?.display?.surface = null
        cover?.display?.surface = null
    }

    fun release() {
        CarScreenActive = false
        detach()
        main.removeCallbacksAndMessages(null)
        dragging = false
        for (screen in listOfNotNull(picture, cover)) {
            try {
                screen.window.dismiss()
            } catch (e: RuntimeException) {
                Log.w(TAG, "dismiss", e)
            }
            screen.display.release()
        }
        host?.destroy()
        host = null
        picture = null
        cover = null
        message = null
    }

    /** Hides the picture and ignores touches while [reason] is not null. */
    fun block(reason: String?) {
        if (reason == why) return
        val switching = (reason == null) != (why == null)
        why = reason
        message?.text = reason
        if (switching && surface != null) route()
    }

    private fun top(): View? {
        val id = picture?.display?.display?.displayId ?: return null
        return WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.display?.displayId == id }
    }

    private fun target(): View? = if (why == null) top() else null

    private fun motion(view: View, down: Long, now: Long, action: Int, x: Float, y: Float) {
        val origin = IntArray(2).also { view.getLocationOnScreen(it) }
        val event = MotionEvent.obtain(down, now, action, x - origin[0], y - origin[1], 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        view.dispatchTouchEvent(event)
        event.recycle()
    }

    fun tap(x: Float, y: Float) {
        val view = target() ?: return
        val t = SystemClock.uptimeMillis()
        tapped = t
        motion(view, t, t, MotionEvent.ACTION_DOWN, x, y)
        motion(view, t, t + 16, MotionEvent.ACTION_UP, x, y)
    }

    // The head unit reports distances, not positions, so drags start at the centre.
    private var dragView: View? = null
    private var dragDown = 0L
    private var dragTime = 0L
    private var dragX = 0f
    private var dragY = 0f
    private var dragging = false
    private val lift = Runnable { release(dragTime + 120) }

    fun drag(dx: Float, dy: Float) {
        val screen = picture?.display?.display ?: return
        main.removeCallbacks(lift)
        if (!dragging) {
            val view = target() ?: return
            val size = android.graphics.Point().also { @Suppress("DEPRECATION") screen.getRealSize(it) }
            dragView = view
            dragging = true
            dragDown = SystemClock.uptimeMillis()
            dragTime = dragDown
            dragX = size.x / 2f
            dragY = size.y / 2f
            motion(view, dragDown, dragDown, MotionEvent.ACTION_DOWN, dragX, dragY)
        }
        dragX -= dx
        dragY -= dy
        dragTime = maxOf(SystemClock.uptimeMillis(), dragTime + 1)
        motion(dragView ?: return, dragDown, dragTime, MotionEvent.ACTION_MOVE, dragX, dragY)
        main.postDelayed(lift, 120)
    }

    fun fling(vx: Float, vy: Float) {
        main.removeCallbacks(lift)
        val view = dragView ?: return
        if (!dragging) return
        repeat(2) {
            dragX += vx * 0.008f
            dragY += vy * 0.008f
            dragTime += 8
            motion(view, dragDown, dragTime, MotionEvent.ACTION_MOVE, dragX, dragY)
        }
        release(dragTime)
    }

    private fun release(at: Long) {
        if (!dragging) return
        dragging = false
        dragView?.let { motion(it, dragDown, at, MotionEvent.ACTION_UP, dragX, dragY) }
        dragView = null
    }

    fun back() {
        val view = target() ?: return
        if (view === picture?.window?.window?.decorView) {
            host?.back()
            return
        }
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
    }

    /** Puts [text] into the focused text field, replacing what is there. */
    fun type(text: String) {
        val field = target()?.findFocus() ?: return
        val info = EditorInfo()
        val input = field.onCreateInputConnection(info) ?: return
        input.deleteSurroundingText(10_000, 10_000)
        input.commitText(text, 1)
        input.performEditorAction(info.imeOptions and EditorInfo.IME_MASK_ACTION)
    }
}
