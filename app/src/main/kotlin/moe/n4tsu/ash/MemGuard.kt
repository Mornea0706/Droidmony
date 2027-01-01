package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import android.system.Os
import droidmony.Fleet
import droidmony.Settings
import java.io.File

/**
 * Container-internal LMK for phones with no root.
 * Android's native lmkd (via ColorOS osvelte) only receives Android app processes as kill candidates: its own logs show
 * "No processes to kill with adj score >= 701 / 103" while HarmonyOS processes get swapped out, and lmkd then kills
 * Android's launcher and Droidmony's foreground process on swap pressure. Processes of the same Android uid can be
 * signalled directly and quietly by this app without shell spawn. So this guard reaps non-protected HarmonyOS app
 * bundles in tiers before memory pressure ever reaches lmkd's low-watermark kill pass. Core services, sceneboard,
 * systemui, input methods and the appspawn daemons are never touched.
 */
class MemGuard {
    private data class Stat(val rssKb: Long, val anonKb: Long, val fileKb: Long, val swapKb: Long, val adj: Int)
    private data class Info(val pid: Int, val label: String, val bundleApp: Boolean, val st: Stat)

    private var lastPassAt = 0L
    private var lastSmapsAt = 0L
    private var lastSmaps = "smaps=skip"
    private var curBucket = "anon"
    private var bootReadyAt = 0L
    private var lastTrimAt = 0L
    private var lastL1At = 0L
    private var lastL2At = 0L
    private var lastL3At = 0L
    @Volatile private var trimming = false
    private var trimCount = 0
    private var l1N = 0
    private var l2N = 0
    private var l3N = 0
    private var lastReap = "-"

    fun tick(c: Context, id: String, run: File, booted: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val trimOn = Store.conf(c, id).on(Settings.MEM_TRIM)
        if (now - lastPassAt >= 3000L) {
            lastPassAt = now
            pass(c, id, run, now, trimOn)
        }
        if (!trimOn || !booted) { bootReadyAt = 0L; return }
        if (bootReadyAt == 0L) bootReadyAt = now
        if (now - bootReadyAt < 20_000L || trimming) return
        if (lastTrimAt != 0L && now - lastTrimAt < 60_000L) return
        lastTrimAt = now
        trimming = true
        Thread({
            try {
                val cmd = TRIM_BUNDLES.joinToString("; ") { "aa force-stop $it >/dev/null 2>&1" }
                val r = Store.shell(c, id, cmd, 35)
                synchronized(this) { trimCount++ }
                android.util.Log.i("mshmem", "bg-trim code=${r.code} n=$trimCount")
            } catch (e: Exception) {
                android.util.Log.w("mshmem", "bg-trim failed", e)
            } finally {
                trimming = false
            }
        }, "msh-mem-trim").apply { isDaemon = true; start() }
    }

    private fun protectedLabel(label: String): Boolean {
        return label.startsWith("com.ohos.sceneboard") ||
            label.startsWith("com.ohos.systemui") ||
            label.contains("inputmethod")
    }

    private fun reap(list: List<Info>): Int {
        var n = 0
        for (p in list) {
            try {
                android.os.Process.killProcess(p.pid)
                n++
            } catch (e: Exception) {
            }
        }
        return n
    }

    private fun pass(c: Context, id: String, run: File, now: Long, trimOn: Boolean) {
        val procs = ArrayList<Info>()
        for (name in (File("/proc").list() ?: emptyArray())) {
            if (name.isEmpty() || !name[0].isDigit()) continue
            val pid = name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val cmd = try { File("/proc/$pid/cmdline").readText() } catch (e: Exception) { continue }
            if (cmd.isEmpty() || Fleet.runtimeRoot(cmd).isNullOrEmpty()) continue
            val label = labelOf(cmd)
            if (label == "helper") continue
            val w = cmd.split('\u0000')
            val isBundle = w.getOrNull(0) == "msh" && w.getOrNull(2).orEmpty().endsWith("/appspawn") && label.startsWith("com.")
            val s = readStat(pid) ?: continue
            procs.add(Info(pid, label, isBundle, s))
        }

        val mi = Store.read(File("/proc/meminfo"))
        val availMb = fieldMb(mi, "MemAvailable")
        val freeMb = fieldMb(mi, "MemFree")
        val swapFree = fieldMb(mi, "SwapFree")
        val swapTot = fieldMb(mi, "SwapTotal")
        val gpuMb = fieldMb(mi, "GPUTotalUsed")
        val swapUsedMb = if (swapTot > swapFree) swapTot - swapFree else 0L

        if (trimOn && procs.size >= 20) {
            val pool = procs.filter { it.bundleApp && !protectedLabel(it.label) }
            if ((availMb in 1L until 1150L) || freeMb < 91L) {
                if (now - lastL3At >= 4000L) {
                    lastL3At = now
                    val sorted = pool.sortedByDescending { it.st.adj }.take(150)
                    val n = reap(sorted)
                    synchronized(this) { l3N += n; lastReap = "L3:$n@${now}" }
                    android.util.Log.i("mshmem", "reap L3 killed=$n avail=${availMb}M free=${freeMb}M")
                }
            } else if ((availMb in 1L until 1900L) || freeMb < 171L || (swapFree in 1L until 3400L)) {
                if (now - lastL2At >= 12000L) {
                    lastL2At = now
                    val sorted = pool.filter { it.st.adj >= 700 }.sortedWith(compareByDescending<Info> { it.st.adj }.thenByDescending { it.st.rssKb }).take(35)
                    val n = reap(sorted)
                    synchronized(this) { l2N += n; lastReap = "L2:$n" }
                    android.util.Log.i("mshmem", "reap L2 killed=$n avail=${availMb}M free=${freeMb}M swapFree=${swapFree}M")
                }
            } else if ((availMb in 1L until 2600L) || freeMb < 321L) {
                if (now - lastL1At >= 20000L) {
                    lastL1At = now
                    val sorted = pool.filter { it.st.adj >= 900 }.sortedByDescending { it.st.rssKb }.take(12)
                    val n = reap(sorted)
                    synchronized(this) { l1N += n; lastReap = "L1:$n" }
                    android.util.Log.i("mshmem", "reap L1 killed=$n avail=${availMb}M free=${freeMb}M")
                }
            }
        }

        val sumAnonMb = procs.sumOf { it.st.anonKb } / 1024
        val hi700 = procs.count { it.st.adj >= 700 }
        val rs = procs.firstOrNull { it.label == "render_service" }
        val sc = procs.firstOrNull { it.label == "com.ohos.sceneboard" }
        val rsPart = if (rs != null) {
            val fd = fdSummary(rs.pid)
            if (now - lastSmapsAt >= 15_000L) { lastSmapsAt = now; lastSmaps = smapsSummary(rs.pid) }
            "rs(${rs.pid}) rss=${rs.st.rssKb / 1024}M a=${rs.st.anonKb / 1024}M f=${rs.st.fileKb / 1024}M sw=${rs.st.swapKb / 1024}M fd=${fd} $lastSmaps"
        } else "rs=none"
        val scPart = if (sc != null) "sc(${sc.pid}) rss=${sc.st.rssKb / 1024}M a=${sc.st.anonKb / 1024}M sw=${sc.st.swapKb / 1024}M" else "sc=none"
        val counts = synchronized(this) { "L1=$l1N L2=$l2N L3=$l3N tr=$trimCount ($lastReap)" }
        val line = "avail=${availMb}M free=${freeMb}M gpu=${gpuMb}M swapUsed=${swapUsedMb}M swapFree=${swapFree}M | msh n=${procs.size} sumAnon=${sumAnonMb}M hi700=$hi700 | $rsPart | $scPart | $counts"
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
        var syn = 0; var dmb = 0; var mal = 0
        for (f in fs) {
            val t = try { Os.readlink("/proc/$pid/fd/$f") } catch (e: Exception) { continue }
            when {
                t.contains("sync_file") -> syn++
                t.contains("dmabuf") || t.contains("dma_heap") -> dmb++
                t.contains("/dev/mali") -> mal++
            }
        }
        return "($syn/$dmb/$mal)"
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
            return "smaps=err"
        }
        fun m(k: String) = "${(rss[k] ?: 0L) / 1024}M"
        return "smapsSum=${sumKb / 1024}M(m=${m("mali")},d=${m("dmb")},f=${m("file")},a=${m("anon")})"
    }

    companion object {
        private val TRIM_BUNDLES = listOf(
            "com.huawei.hms.adsservice", "com.huawei.hmos.spamshield", "com.ohos.mms", "com.ohos.telephonydataability",
            "com.huawei.hmos.cellbroadcast", "com.huawei.hmsapp.intelligent", "com.huawei.hmos.aidispatchservice",
            "com.huawei.hmos.aidataservice", "com.huawei.hms.pafservice", "com.huawei.hmos.hiviewcare",
            "com.huawei.hmos.brid", "com.huawei.hmos.vassistant", "com.huawei.hmos.clouddrive", "com.huawei.hmos.superdevice",
            "com.huawei.hmos.health.core", "com.huawei.hmos.ecaengine", "com.huawei.hmos.hsdr", "com.huawei.hmos.fut",
            "com.huawei.hmos.asde", "com.huawei.hmos.skytone"
        )
    }
}
