package com.lagradost.vlxx

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VLXXPlugin : Plugin() {
    override fun load(context: Context) {
        VLXXLogger.init(context.applicationContext ?: context)
        registerMainAPI(VLXXProvider())
    }
}
