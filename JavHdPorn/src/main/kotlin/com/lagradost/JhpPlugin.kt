package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class JhpPlugin : Plugin() {
    override fun load(context: Context) {
        JhpLog.init(context)
        JhpPrefs.init(context)
        registerMainAPI(JavHdPornProvider())
        openSettings = { ctx -> JhpPrefs.showSettings(ctx) }
    }
}
