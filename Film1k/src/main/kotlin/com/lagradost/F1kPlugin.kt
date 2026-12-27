package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class F1kPlugin : Plugin() {
    override fun load(context: Context) {
        F1kLog.init(context)
        F1kPrefs.init(context)
        AutoSub.appContext = context.applicationContext ?: context
        registerMainAPI(Film1kProvider())
        openSettings = { ctx -> F1kPrefs.showSettings(ctx) }
    }
}
