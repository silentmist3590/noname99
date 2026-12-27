package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FxcPlugin : Plugin() {
    override fun load(context: Context) {
        FxcLog.init(context)
        FxcPrefs.init(context)
        AutoSub.appContext = context.applicationContext ?: context
        registerMainAPI(FullxcinemaProvider())
        openSettings = { ctx -> FxcPrefs.showSettings(ctx) }
    }
}
