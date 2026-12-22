package com.nuvio.android.car

import android.app.Dialog

/** Called from every Dialog constructor in the full build (see androidApp/build.gradle.kts). */
object CarDialogs {
    private const val TYPE_PRIVATE_PRESENTATION = 2030 // hidden constant; the type Presentation uses on our display

    @JvmStatic
    @Suppress("DEPRECATION")
    fun adopt(dialog: Dialog) {
        val window = dialog.window ?: return
        if (window.windowManager.defaultDisplay.name == "nuvio") window.setType(TYPE_PRIVATE_PRESENTATION)
    }
}
