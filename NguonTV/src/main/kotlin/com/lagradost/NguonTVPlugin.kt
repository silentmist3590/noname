package com.lagradost

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NguontvPlugin : Plugin() {
    override fun load(context: Context) {
        ClipboardLogger.init(context)
        NguontvProvider.appContext = context.applicationContext ?: context
        registerMainAPI(NguontvProvider())
    }
}
