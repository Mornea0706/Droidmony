package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import android.system.Os
import droidmony.Fleet
import java.io.File

/**
 * Pure read-only observer for memory diagnostics: never kills or force-stops anything.
 * Watches the Android host process itself (dmabuf count & bytes held by Main, e.g. screen.cc buffers),
 * plus HarmonyOS processes and system memory/swap figures.
 */
class MemGuard {
    private var lastAt = 0L

    fun tick(c: Context, id: String, run: File, booted: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt < 5000L) return
        lastAt = now
        try { pass(run) } catch (e: Exception) { android.util.Log.w("mshmem", "pass", e) }
    }

    private data class DmStats(val count: Int, val mb: Long, val syn: Int)

    private fun dmDetailed(pidPath: String): DmStats {
        val fs = File("$pidPath/fd").list() ?: return DmStats(-1, -1, 0)
        var n = 0; var bytes = 0L; var syn = 0
        for (f in fs) {
            val link = try { Os.readlink("$pidPath/fd/$f") } catch (e: Exception) { continue }
            if (link.contains("dmabuf")) {
                n++
                try {
                    File("$pidPath/fdinfo/$f").forEachLine { l ->
                        if (l.startsWith("size:")) bytes += l.substring(5).trim().toLongOrNull() ?: 0L
                    }
                } catch (e: Exception) { }
            } else if (link.contains("sync_file")) syn++
        }
        return DmStats(n, bytes / 1048576L, syn)
    }

    private fun pass(run: File) {
        val selfDm = dmDetailed("/proc/self")
        val st = selfStatus()
        var mshN = 0; var mshAnonMb = 0L; var mshSwapMb = 0L
        var rsTxt = "rs=none"
        for (name in (File("/proc").list() ?: emptyArray())) {
            if (name.isEmpty() || !name[0].isDigit()) continue
            val cmd = try { File("/proc/$name/cmdline").readText() } catch (e: Exception) { continue }
            if (cmd.isEmpty() || Fleet.runtimeRoot(cmd).isNullOrEmpty()) continue
            val w = cmd.split('\u0000')
            val prog = w.getOrNull(2).orEmpty()
            val s = readSmall("/proc/$name/status") ?: continue
            mshN++
            mshAnonMb += s[1]
            mshSwapMb += s[3]
            if (prog.endsWith("/render_service")) {
                val dm = dmDetailed("/proc/$name")
                rsTxt = "rs(${name}) rss=${s[0]}M a=${s[1]}M sw=${s[3]}M dm=${dm.count}/${dm.mb}M syn=${dm.syn}"
            }
        }
        val mi = Store.read(File("/proc/meminfo"))
        val avail = fieldMb(mi, "MemAvailable")
        val free = fieldMb(mi, "MemFree")
        val swapFree = fieldMb(mi, "SwapFree")
        val gpu = fieldMb(mi, "GPUTotalUsed")
        val ion = fieldMb(mi, "IonTotalUsed")
        val line = "MAIN dm=${selfDm.count}(${selfDm.mb}M) syn=${selfDm.syn} rss=${st[0]}M a=${st[1]}M f=${st[2]}M sw=${st[3]}M | " +
            "sys avail=${avail}M free=${free}M gpu=${gpu}M ion=${ion}M swapFree=${swapFree}M | " +
            "msh n=$mshN aSum=${mshAnonMb}M swSum=${mshSwapMb}M | $rsTxt"
        try { Store.write(File(run, "memdiag"), line + "\n") } catch (e: Exception) { }
        android.util.Log.i("mshmem", line)
    }

    private fun selfStatus(): LongArray = readSmall("/proc/self/status") ?: LongArray(4)
    private fun readSmall(path: String): LongArray? {
        var rss = 0L; var a = 0L; var f = 0L; var sw = 0L
        return try {
            File(path).forEachLine { l ->
                val i = l.indexOf(':')
                if (i > 0) {
                    val v = l.substring(i + 1).filter { it.isDigit() }.toLongOrNull() ?: 0L
                    when (l.substring(0, i)) {
                        "VmRSS" -> rss = v / 1024
                        "RssAnon" -> a = v / 1024
                        "RssFile" -> f = v / 1024
                        "VmSwap" -> sw = v / 1024
                    }
                }
            }
            longArrayOf(rss, a, f, sw)
        } catch (e: Exception) { null }
    }

    private fun fieldMb(mi: String, key: String): Long {
        for (l in mi.lineSequence()) if (l.startsWith("$key:")) {
            return l.substring(l.indexOf(':') + 1).filter { it.isDigit() }.toLongOrNull() ?: 0L
        }
        return 0L
    }
}
