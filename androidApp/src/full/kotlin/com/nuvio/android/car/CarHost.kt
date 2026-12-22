package com.nuvio.android.car

import android.app.Activity
import android.os.Handler
import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner

/** What an activity would normally give Compose. */
internal class CarHost : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner,
    OnBackPressedDispatcherOwner, ActivityResultRegistryOwner, NavigationEventDispatcherOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore = ViewModelStore()
    override val savedStateRegistry get() = saved.savedStateRegistry
    override val onBackPressedDispatcher = OnBackPressedDispatcher()
    override val navigationEventDispatcher =
        NavigationEventDispatcher(onBackCompletedFallback = { onBackPressedDispatcher.onBackPressed() })
    private val backInput = DirectNavigationEventInput().also { navigationEventDispatcher.addInput(it) }
    override val activityResultRegistry = object : ActivityResultRegistry() {
        // Nothing can be picked from the car, so every picker comes back cancelled.
        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            Handler(Looper.getMainLooper()).post { dispatchResult(requestCode, Activity.RESULT_CANCELED, null) }
        }
    }

    init {
        saved.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun back() = backInput.backCompleted()

    fun destroy() {
        navigationEventDispatcher.dispose()
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }
}
