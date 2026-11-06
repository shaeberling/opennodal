package com.saschah.opensphere

import android.app.Application
import com.saschah.opensphere.platform.initSharedApp

/** Hands the shared code a Context; everything else is in :shared. */
class OpenSphereApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        initSharedApp(applicationContext)
    }
}
