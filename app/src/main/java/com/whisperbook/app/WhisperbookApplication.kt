package com.whisperbook.app

import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.whisperbook.app.diagnostics.BetaDiagnostics
import com.whisperbook.app.integration.WhisperbookAppContainer

class WhisperbookApplication : Application() {
    lateinit var container: WhisperbookAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val processName = if (android.os.Build.VERSION.SDK_INT >= 28) getProcessName() else {
            getSystemService(android.app.ActivityManager::class.java).runningAppProcesses
                ?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName.orEmpty()
        }
        if (processName.endsWith(":pack_speech")) return
        BetaDiagnostics.initialize(this)
        PDFBoxResourceLoader.init(this)
        container = WhisperbookAppContainer(this)
    }
}
