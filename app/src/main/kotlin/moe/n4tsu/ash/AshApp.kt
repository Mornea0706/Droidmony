package moe.n4tsu.ash

import android.app.Application
import rikka.shizuku.ShizukuProvider

/** Initializes multi-process Shizuku support across the default process (Main/Net) and :home (UI). */
class AshApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val primary = getProcessName() == packageName
        ShizukuProvider.enableMultiProcessSupport(primary)
        ShizukuBridge.init(this, primary)
    }
}
