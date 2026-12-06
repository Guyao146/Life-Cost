package com.lifecost.app

import android.app.Application

class LifeCostApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: LifeCostApp
            private set
    }
}
