package com.example.tzlookup.sample

import android.app.Application
import com.example.tzlookup.FastTimezoneFinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SampleApp : Application() {

    lateinit var timezoneFinder: FastTimezoneFinder
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        timezoneFinder = FastTimezoneFinder(this)
        appScope.launch {
            timezoneFinder.warmUp()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            timezoneFinder.clearMemoryCache()
        }
    }
}
