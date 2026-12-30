package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class LfPlugin : Plugin() {
    override fun load(context: Context) {
        LfLog.init(context)
        LfPrefs.init(context)
        AutoSub.appContext = context.applicationContext ?: context
        registerMainAPI(LustFocusProvider())
        openSettings = { ctx -> LfPrefs.showSettings(ctx) }
    }
}
