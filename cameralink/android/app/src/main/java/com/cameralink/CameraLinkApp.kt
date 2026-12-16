package com.cameralink

import android.app.Application

class CameraLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Streamer.init(this)
    }
}
