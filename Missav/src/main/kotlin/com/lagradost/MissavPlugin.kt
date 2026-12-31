package com.lagradost.missav

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MissavPlugin : Plugin() {
    override fun load(context: Context) {
        MissavLogger.init(context.applicationContext ?: context)
        MissavLogger.reset() // Xóa log cũ khi plugin được load lại
        registerMainAPI(MissavProvider())
    }
}
