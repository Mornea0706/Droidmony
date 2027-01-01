package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import android.system.Os
import droidmony.Fleet
import droidmony.Settings
import java.io.File
import java.io.FileOutputStream

/**
 * Keeps HarmonyOS from turning into a memory-pressure storm on phones with no root:
 * - Android gives children of the foreground app oom_score_adj 0, so LMK protects ad and SMS apps as if they were in front.
 *   Unprivileged processes may LOWER oom_score_adj: display and input processes get negative values, background apps keep 0.
 * - Some bundles (ads, SMS, spam shield, telephony data, cell broadcast) hold 80-120 MB each although this container has no
 *   telephony calls or SMS. When enabled they are stopped gently with HarmonyOS' own `aa force-stop` (not SIGKILL, which
 *   HarmonyOS counts as an abnormal exit and restarts). Once boot has settled and then every 2 minutes if they return.
 * - Writes a small run/memdiag snapshot (and logcat tag mshmem) with fd counts and mapping RSS by kind for diagnosis.
 */
class MemGuard {
    private data class Stat(val rss: Long, val anon: Long, val file: Long, val swap: Long, val adj: Int)
    private data class Info(val pid: Int, val label: String, val s: Stat)

    private var lastPassAt = 0L
    private var lastSmapsAt = 0L
    private var bootReadyAt = 0L
    private var lastTrimAt = 0L
    @Volatile private var trimming = false
    private var adjOkTotal = 0
    private var adjDenyTotal = 0
    private var lastSmaps = "smaps=skip"
    private var curBucket = "anon"

    fun tick(c: Context, id: String, run: File, booted: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPassAt >= 5000L) {
            lastPassAt = now
            pass(run, now)
        }
        val trimOn = Store.conf(c, id).on(Settings.MEM_TRIM)
        if (!trimOn || !booted) { bootReadyAt = 0L; return }
        if (bootReadyAt == 0L) bootReadyAt = now
        if (now - bootReadyAt < 30_000L) return
        if (lastTrimAt != 0L && now - lastTrimAt < 120_000L) return
        if (trimming) return
        lastTrimAt = now
        trimming = true
        Thread({
            try {
                val cmd = TRIM_BUNDLES.joinToString("; ") { "aa force-stop $it >/dev/null 2>&1" }
                val r = Store.shell(c, id, cmd, 45)
                android.util.Log.i("mshmem", "bg-trim code=${r.code} text=${r.text.take(120)}")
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
            val target = when {
                label in OOM_DISPLAY || label == "init" -> -20
                label in OOM_SYSTEM -> -10
                else -> 0
            }
            if (target != 0 && s.adj > target) {
                try {
                    FileOutputStream(File("/proc/$pid/oom_score_adj"), false).use { it.write(target.toString().toByteArray()) }
                    adjOkTotal++
                } catch (e: Exception) {
                    adjDenyTotal++
                }
            }
        }

        val mi = Store.read(File("/proc/meminfo"))
        val availMb = fieldMb(mi, "MemAvailable")
        val swapMb = fieldMb(mi, "SwapFree")
        val sumAnonMb = procs.sumOf { it.s.anon } / 1024
        val rs = procs.firstOrNull { it.label == "render_service" }
        val sc = procs.firstOrNull { it.label == "com.ohos.sceneboard" }
        val rsPart = if (rs != null) {
            val fd = fdSummary(rs.pid)
            if (now - lastSmapsAt >= 10_000L) { lastSmapsAt = now; lastSmaps = smapsSummary(rs.pid) }
            "rs(${rs.pid}) rss=${rs.s.rss / 1024}M a=${rs.s.anon / 1024}M f=${rs.s.file / 1024}M sw=${rs.s.swap / 1024}M $fd $lastSmaps"
        } else "rs=none"
        val scPart = if (sc != null) "sc(${sc.pid}) rss=${sc.s.rss / 1024}M sw=${sc.s.swap / 1024}M" else "sc=none"
        val line = "avail=${availMb}M swapFree=${swapMb}M | msh n=${procs.size} sumAnon=${sumAnonMb}M | $rsPart | $scPart | adj ok=$adjOkTotal deny=$adjDenyTotal"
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
        val rss = HashMap<String, Long>(); val cnt = HashMap<String, Int>()
        try {
            File("/proc/$pid/smaps").forEachLine { l ->
                if (l.startsWith("Rss:")) {
                    val k = curBucket
                    rss[k] = (rss[k] ?: 0L) + kb(l, 3)
                    cnt[k] = (cnt[k] ?: 0) + 1
                } else {
                    val p = l.split(WHITESPACE)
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
        fun m(k: String) = "${(rss[k] ?: 0L) / 1024}M/${cnt[k] ?: 0}"
        return "smaps[mali=${m("mali")} dmb=${m("dmb")} arena=${m("arena")} mfd=${m("mfd")} file=${m("file")} anon=${m("anon")}]"
    }

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private val OOM_DISPLAY = setOf("render_service", "composer_host", "allocator_host")
        private val OOM_SYSTEM = setOf("com.ohos.sceneboard", "multimodalinput", "foundation", "samgr", "audio_server", "powermgr", "appspawn")
        private val TRIM_BUNDLES = listOf("com.huawei.hms.adsservice", "com.huawei.hmos.spamshield", "com.ohos.mms", "com.ohos.telephonydataability", "com.huawei.hmos.cellbroadcast")
    }
}
