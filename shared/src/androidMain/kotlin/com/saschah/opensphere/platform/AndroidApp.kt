package com.saschah.opensphere.platform

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import androidx.compose.ui.platform.ComposeView
import com.saschah.opensphere.ui.OpenSphereApp

/** The application context, for everything below that Android only hands to a Context. */
@SuppressLint("StaticFieldLeak")
internal lateinit var appContext: Context

/** Called once from Application.onCreate. */
fun initSharedApp(context: Context) {
    appContext = context.applicationContext
}

/** The whole app as a View, so the app module needs no Compose compiler of its own. */
fun openSphereAppView(context: Context, options: LaunchOptions): View = ComposeView(context).apply {
    setContent { OpenSphereApp(options) }
}
