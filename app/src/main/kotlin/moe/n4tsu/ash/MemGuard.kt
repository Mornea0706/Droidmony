package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import android.system.Os
import droidmony.Fleet
import droidmony.Settings
import java.io.File

/**
 * Keeps HarmonyOS from turning into a memory-pressure storm on phones with no root:
 * - oom_score_adj is set by the runtime itself in each process (writing another process's oom_score_adj and lowering one's
 *   own both need privileges an Android app lacks). Here we only watch the tiers it achieved.
 * - Bundles that only do telephony, ads, spam filtering or AI background work hold 80-150 MB each with nothing to do on this
 *   container. They are stopped gently with HarmonyOS' own `aa force-stop` (not SIGKILL, which HarmonyOS counts as an
 *   abnormal exit and restarts) once boot has settled, and sooner or more often when MemAvailable drops.
 * - Writes a small run/memdiag snapshot (and logcat tag mshmem) with fd counts and mapping RSS by kind for diagnosis.
 */
class MemGuard {
    private data class Stat(val mshRssKb: Long, val anonKb: Long, val fileKb: Long, val swapKb: Long, val adj: Int)
    private data class Info(val pid: Int, val label: String, val st: Stat)

    private var lastPassAt = 0L
    private var lastSmapsAt = 0L
    private var lastSmaps = "smaps=skip"
    private var curBucket = "anon"
    private var bootReadyAt = 0L
    private var lastTrimAt = 0L
    @Volatile private var trimming = false
    private var trimsDone = 0
    private var lastAvailMb = 0L

    fun tick(c: Context, id: String, run: File, booted: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPassAt >= 5000L) {
            lastPassAt = now
            pass(run, now)
        }
        val trimOn = Store.conf(c, id).on(Settings.MEM_TRIM)
        if (!trimOn || !booted) { bootReadyAt = 0L; return }
        if (bootReadyAt == 0L) bootReadyAt = now
        if (now - bootReadyAt < 20_000L || trimming) return
        val lowMem = lastAvailMb in 1 until 2500L
        val gap = now - lastTrimAt
        if (lastTrimAt != 0L && if (lowMem) gap < 35_000L else gap < 120_000L) return
        lastTrimAt = now
        trimming = true
        val why = if (lowMem) "lowmem(${lastAvailMb}M)" else "periodic"
        Thread({
            try {
                val cmd = TRIM_BUNDLES.joinToString("; ") { "aa force-stop $it >/dev/null 2>&1" }
                val r = Store.shell(c, id, cmd, 40)
                synchronized(this) { trimsDone++ }
                android.util.Log.i("mshmem", "bg-trim($why) code=${r.code} text=${r.text.take(80)}")
            } catch (e: Exception) {
                android.util.Log.w("mshmem", "bg-trim failed", e)
            } finally {
                trimming = false
            }
        }, "msh-mem-trim").apply { isDaemon = true; start() }
    }

    private fun pass(run: File, now: Long) {
        val procs = ArrayList<Info>()
        for (name in (File("/proc").list() ?: emptyArray())) {
            if (name.isEmpty() || !name[0].isDigit()) continue
            val pid = name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val cmd = try { File("/proc/$pid/cmdline").readText() } catch (e: Exception) { continue }
            if (cmd.isEmpty() || Fleet.runtimeRoot(cmd).isNullOrEmpty()) continue
            val label = labelOf(cmd)
            if (label == "helper") continue
            val s = readStat(pid) ?: continue
            procs.add(Info(pid, label, s))
        }

        val mi = Store.read(File("/proc/meminfo"))
        val availMb = fieldMb(mi, "MemAvailable")
        val swapFree = fieldMb(mi, "SwapFree")
        val swapTot = fieldMb(mi, "SwapTotal")
        lastAvailMb = availMb
        val swapUsedMb = if (swapTot > swapFree) swapTot - swapFree else 0L
        val sumAnonMb = procs.sumOf { it.st.anonKb } / 1024
        var adj0 = 0; var adjMid = 0; var adjHigh = 0
        for (p in procs) {
            when {
                p.st.adj >= 700 -> adjHigh++
                p.st.adj > 0 -> adjMid++
                else -> adj0++
            }
        }
        val rs = procs.firstOrNull { it.label == "render_service" }
        val sc = procs.firstOrNull { it.label == "com.ohos.sceneboard" }
        val rsPart = if (rs != null) {
            val fd = fdSummary(rs.pid)
            if (now - lastSmapsAt >= 10_000L) { lastSmapsAt = now; lastSmaps = smapsSummary(rs.pid) }
            "rs(${rs.pid}) rss=${rs.st.mshRssKb / 1024}M a=${rs.st.anonKb / 1024}M f=${rs.st.fileKb / 1024}M sw=${rs.st.swapKb / 1024}M adj=${rs.st.adj} $fd $lastSmaps"
        } else "rs=none"
        val scPart = if (sc != null) "sc(${sc.pid}) rss=${sc.st.mshRssKb / 1024}M a=${sc.st.anonKb / 1024}M sw=${sc.st.swapKb / 1024}M adj=${sc.st.adj}" else "sc=none"
        val tr = synchronized(this) { trimsDone }
        val line = "avail=${availMb}M swapUsed=${swapUsedMb}M swapFree=${swapFree}M | msh n=${procs.size} sumAnon=${sumAnonMb}M adj0=$adj0 adjMid=$adjMid adjHi=$adjHigh | $rsPart | $scPart | trim=$tr"
        try { Store.write(File(run, "memdiag"), line + "\n") } catch (e: Exception) { }
        android.util.Log.i("mshmem", line)
    }

    private fun labelOf(cmd: String): String {
        val w = cmd.split('\u0000')
        if (w.getOrNull(0) == "msh") {
            val p = w.getOrNull(2).orEmpty()
            return if (p.endsWith("/sa_main") || p.endsWith("/appspawn")) w.getOrNull(3).orEmpty().ifEmpty { p.substringAfterLast('/') } else p.substringAfterLast('/')
        }
        if (w.getOrNull(1) == "-d") return "helper"
        if (w.any { it == "/system/bin/init" || it.startsWith("/system/bin/init ") }) return "init"
        return "other"
    }

    private fun readStat(pid: Int): Stat? {
        var rss = 0L; var anon = 0L; var file = 0L; var swap = 0L
        return try {
            File("/proc/$pid/status").forEachLine { l ->
                val i = l.indexOf(':')
                if (i > 0) {
                    when (l.substring(0, i)) {
                        "VmRSS" -> rss = kb(l, i)
                        "RssAnon" -> anon = kb(l, i)
                        "RssFile" -> file = kb(l, i)
                        "VmSwap" -> swap = kb(l, i)
                    }
                }
            }
            val adj = try { File("/proc/$pid/oom_score_adj").readText().trim().toIntOrNull() ?: 0 } catch (e: Exception) { 0 }
            Stat(rss, anon, file, swap, adj)
        } catch (e: Exception) { null }
    }

    private fun kb(l: String, colon: Int) = l.substring(colon + 1).filter { it.isDigit() }.toLongOrNull() ?: 0L

    private fun fieldMb(mi: String, key: String): Long {
        for (l in mi.lineSequence()) if (l.startsWith("$key:")) return kb(l, l.indexOf(':')) / 1024
        return 0L
    }

    private fun fdSummary(pid: Int): String {
        val fs = File("/proc/$pid/fd").list() ?: return "fd=denied"
        var syn = 0; var dmb = 0; var mal = 0; var sck = 0; var other = 0
        for (f in fs) {
            val t = try { Os.readlink("/proc/$pid/fd/$f") } catch (e: Exception) { continue }
            when {
                t.contains("sync_file") -> syn++
                t.contains("dmabuf") || t.contains("dma_heap") -> dmb++
                t.contains("/dev/mali") -> mal++
                t.startsWith("socket:") -> sck++
                else -> other++
            }
        }
        return "fd=${fs.size}(syn=$syn,dmb=$dmb,mal=$mal,sck=$sck,o=$other)"
    }

    private fun smapsSummary(pid: Int): String {
        val rss = HashMap<String, Long>()
        var sumKb = 0L
        curBucket = "anon"
        try {
            File("/proc/$pid/smaps").forEachLine { l ->
                if (l.startsWith("Rss:")) {
                    val v = kb(l, l.indexOf(':'))
                    rss[curBucket] = (rss[curBucket] ?: 0L) + v
                    sumKb += v
                } else {
                    val p = l.split(Regex("\\s+"))
                    if (p.size >= 5 && p[0].contains('-')) {
                        val path = if (p.size >= 6) p[5] else ""
                        curBucket = when {
                            path.isEmpty() || path.startsWith("[") -> "anon"
                            path.contains("/dev/mali") -> "mali"
                            path.contains("dmabuf") || path.contains("dma_heap") -> "dmb"
                            path.contains("/run/arena") -> "arena"
                            path.startsWith("/memfd") || path.contains("memfd:") -> "mfd"
                            else -> "file"
                        }
                    }
                }
            }
        } catch (e: Exception) {
            return "smaps=err(${e.javaClass.simpleName})"
        }
        fun m(k: String) = "${(rss[k] ?: 0L) / 1024}M"
        return "smapsSum=${sumKb / 1024}M[mali=${m("mali")} dmb=${m("dmb")} arena=${m("arena")} mfd=${m("mfd")} file=${m("file")} anon=${m("anon")}]"
    }

    companion object {
        private val TRIM_BUNDLES = listOf(
            "com.huawei.hms.adsservice", "com.huawei.hmos.spamshield", "com.ohos.mms", "com.ohos.telephonydataability",
            "com.huawei.hmos.cellbroadcast", "com.huawei.hmsapp.intelligent", "com.huawei.hmos.aidispatchservice",
            "com.huawei.hmos.aidataservice", "com.huawei.hms.pafservice", "com.huawei.hmos.hiviewcare"
        )
    }
}
