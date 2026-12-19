package com.saschah.opennodal

import android.app.Application
import com.saschah.opennodal.platform.initSharedApp

/** Hands the shared code a Context; everything else is in :shared. */
class OpenNodalApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        initSharedApp(applicationContext)
    }
}
