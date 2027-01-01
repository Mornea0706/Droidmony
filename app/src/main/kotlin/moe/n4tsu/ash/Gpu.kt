package moe.n4tsu.ash

/** Settings for the driver HarmonyOS draws with, determined on Android's side. */
object Gpu {
    private val mali = java.io.File("/dev/mali0").exists()
    @JvmStatic private external fun hint(): Int
    @JvmStatic fun environment(): Map<String, String> = try {
        val base = droidmony.Graphics.environment(android.os.Build.SOC_MODEL, mali) {
            System.loadLibrary("gpu"); val h = hint()
            if (h >= 0) android.util.Log.i("msh", "Adreno 740: Android's driver ${if (h == 1) "sets" else "does not set"} the hint for compressed pictures")
            h
        }
        // Pure observation on Mali: counts CSF notification waits that slept a full 20 ms slice despite work finishing, logged once a second.
        if (mali) base + mapOf("PANVK_KBASE_WAIT_STATS" to "1") else base
    } catch (e: Throwable) { android.util.Log.w("msh", "gpu", e); emptyMap() }
}
