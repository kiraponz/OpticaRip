package com.kira3.imageripping

import android.app.Application

class OpticaRipApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppText.init(this)
    }
}
