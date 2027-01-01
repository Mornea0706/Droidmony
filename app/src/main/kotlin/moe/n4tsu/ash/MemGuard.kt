package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import android.system.Os
import droidmony.Fleet
import droidmony.Settings
import java.io.File

/**
 * Keeps HarmonyOS idle background/preloaded bundles from starving Android into killing
 * launcher or this app, while never fighting AppMS:
 * - Cleans only through HarmonyOS' own `aa force-stop` (never SIGKILL, which AppMS treats as a crash).
 * - Protects desktop, keyboard, foreground apps, open missions, UI-extension hosts, isKeepAlive bundles,
 *   bundles with active connections (on gentle passes), and system services.
 * - Aborts a trim pass entirely if `aa dump` output is missing or malformed.
 * - Also records read-only memory/GPU/dmabuf diagnostics to run/memdiag and logcat tag mshmem.
 */
class MemGuard {
    private var lastAt = 0L
    private var lastAvailMb = 4000L
    private val lock = Any()
    private var bootedAt = 0L
    private var lastTrimAt = 0L
    private var bootTrimDone = false
    private var trimming = false
    private val lastBundleTrim = HashMap<String, Long>()
    private val bundleStrikes = HashMap<String, Int>()
    private val quarantineUntil = HashMap<String, Long>()

    fun tick(c: Context, id: String, run: File, booted: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt >= 5000L) {
            lastAt = now
            try { pass(run) } catch (e: Exception) { android.util.Log.w("mshmem", "pass", e) }
        }
        val conf = try { Store.conf(c, id) } catch (e: Exception) { null }
        if (conf == null || !conf.on(Settings.MEM_TRIM)) return
        var modePressure = false
        synchronized(lock) {
            if (!booted) { bootedAt = 0L; bootTrimDone = false; return }
            if (bootedAt == 0L) bootedAt = now
            if (trimming) return
            if (now - bootedAt < 25_000L) return
            if (now - lastTrimAt < 20_000L) return
            val pressure = lastAvailMb in 1..2300
            val baseline = !bootTrimDone && now - bootedAt >= 30_000L
            if (!pressure && !baseline) return
            if (baseline) bootTrimDone = true
            modePressure = pressure
            trimming = true
            lastTrimAt = now
        }
        val t = Thread({
            try { doTrim(c, id, modePressure) } catch (e: Exception) { android.util.Log.w("mshmem", "trim", e) }
            finally { synchronized(lock) { trimming = false } }
        }, "msh-mem-trim")
        t.isDaemon = true
        t.start()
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
                rsTxt = "rs($name) rss=${s[0]}M a=${s[1]}M sw=${s[3]}M dm=${dm.count}/${dm.mb}M syn=${dm.syn}"
            }
        }
        val mi = Store.read(File("/proc/meminfo"))
        val avail = fieldMb(mi, "MemAvailable")
        lastAvailMb = avail
        val free = fieldMb(mi, "MemFree")
        val swapFree = fieldMb(mi, "SwapFree")
        val gpu = fieldMb(mi, "GPUTotalUsed")
        val ion = fieldMb(mi, "IonTotalUsed")
        val oomk = readOomKill()
        val line = "MAIN dm=${selfDm.count}(${selfDm.mb}M) syn=${selfDm.syn} rss=${st[0]}M a=${st[1]}M f=${st[2]}M sw=${st[3]}M | " +
            "sys avail=${avail}M free=${free}M gpu=${gpu}M ion=${ion}M swapFree=${swapFree}M oomk=$oomk | " +
            "msh n=$mshN aSum=${mshAnonMb}M swSum=${mshSwapMb}M | $rsTxt"
        try { Store.write(File(run, "memdiag"), line + "\n") } catch (e: Exception) { }
        android.util.Log.i("mshmem", line)
    }

    private fun readOomKill(): Long = try {
        var v = -1L
        File("/proc/vmstat").forEachLine { l ->
            if (v < 0L && l.startsWith("oom_kill ")) v = l.substring(9).trim().toLongOrNull() ?: -1L
        }
        v
    } catch (e: Exception) { -1L }

    private fun doTrim(c: Context, id: String, pressure: Boolean) {
        val r = Store.shell(c, id, "aa dump -a 2>/dev/null; echo __R_SEP__; aa dump -r 2>/dev/null", 18, 2 shl 20)
        val txt = r.text
        if (r.code != 0 || !txt.contains("__R_SEP__")) {
            android.util.Log.i("mshmem", "bg-trim skip: shell failed code=${r.code}")
            return
        }
        val parts = txt.split("__R_SEP__", limit = 2)
        val aPart = parts[0]
        val rPart = parts[1]
        if (!aPart.contains("current mission lists") || !aPart.contains("AbilityRecord ID #") || !rPart.contains("AppRunningRecord")) {
            android.util.Log.i("mshmem", "bg-trim skip: incomplete aa dump")
            return
        }

        val keepAlive = HashSet<String>()
        val connected = HashSet<String>()
        val fg = HashSet<String>()
        val nonReady = HashSet<String>()
        val fgPids = HashSet<Int>()
        val uiextPids = HashSet<Int>()

        val bRe = Regex("bundle name \\[([^\\]]+)\\]")
        val connRe = Regex("Connections:\\s*(\\d+)")
        val blkRe = Regex("(?:^\\s*uri \\[[^\\n]*\\n)?\\s*AbilityRecord ID #[\\s\\S]*?(?=^\\s*uri \\[|^\\s*AbilityRecord ID #|^\\s{2}[A-Za-z][A-Za-z0-9 ]*:\\s*$|\\z)", RegexOption.MULTILINE)
        for (m in blkRe.findAll(aPart)) {
            val seg = m.value
            val b = bRe.find(seg)?.groupValues?.get(1) ?: continue
            if (seg.contains("isKeepAlive: true")) keepAlive.add(b)
            val cm = connRe.find(seg)
            if (cm != null && (cm.groupValues[1].toIntOrNull() ?: 0) > 0) connected.add(b)
            if (seg.contains("state #FOREGROUND") || seg.contains("app state #FOREGROUND")) fg.add(b)
        }
        val ms = aPart.indexOf("current mission lists:{")
        if (ms >= 0) {
            val me0 = aPart.indexOf("ExtensionRecords:", ms)
            val me = if (me0 > ms) me0 else (ms + 4000).coerceAtMost(aPart.length)
            val msec = aPart.substring(ms, me)
            bRe.findAll(msec).forEach { fg.add(it.groupValues[1]) }
            Regex("uri \\[/([^/\\]]+)/").findAll(msec).forEach { fg.add(it.groupValues[1]) }
        }

        val nmRe = Regex("process name \\[([^\\]]+)\\]")
        val stRe = Regex("state #(\\S+)")
        val pidRe = Regex("pid #(\\d+)")
        val prRe = Regex("AppRunningRecord ID #[\\s\\S]*?(?=^\\s*AppRunningRecord ID #|\\z)", RegexOption.MULTILINE)
        for (m in prRe.findAll(rPart)) {
            val seg = m.value
            val nm = nmRe.find(seg)?.groupValues?.get(1) ?: continue
            val b = nm.substringBefore(':')
            val st = stRe.find(seg)?.groupValues?.get(1) ?: "?"
            if (st == "FOREGROUND") {
                fg.add(b)
                pidRe.findAll(seg).forEach { m2 -> val v = m2.groupValues[1].toIntOrNull(); if (v != null && v > 0) fgPids.add(v) }
            } else if (st != "READY" && st != "BACKGROUND") {
                nonReady.add(b)
            }
            val up = seg.indexOf("uiextension provider")
            if (up >= 0) pidRe.findAll(seg.substring(up)).forEach { m2 -> uiextPids.add(m2.groupValues[1].toIntOrNull() ?: -1) }
        }

        val foot = HashMap<String, Int>()
        val pidBase = HashMap<Int, String>()
        for (name in (File("/proc").list() ?: emptyArray())) {
            if (name.isEmpty() || !name[0].isDigit()) continue
            val pid = name.toIntOrNull() ?: continue
            val cmd = try { File("/proc/$name/cmdline").readText() } catch (e: Exception) { continue }
            if (cmd.isEmpty() || Fleet.runtimeRoot(cmd).isNullOrEmpty()) continue
            val w = cmd.split('\u0000')
            if (w.getOrNull(2)?.endsWith("/appspawn") != true) continue
            val arg3 = w.getOrNull(3).orEmpty()
            val base = arg3.substringBefore(':')
            if (!base.startsWith("com.") || !SAFE_BUNDLE.matches(base)) continue
            pidBase[pid] = base
            val s = readSmall("/proc/$pid/status") ?: continue
            if (pid in uiextPids || pid in fgPids) fg.add(base) else foot[base] = (foot[base] ?: 0) + (s[1] + s[3]).toInt()
        }

        val now = SystemClock.elapsedRealtime()
        val candidates = ArrayList<Pair<String, Int>>()
        for ((b, fp) in foot) {
            if (b in fg || b in keepAlive || b in nonReady) continue
            if (isProtected(b)) continue
            if (!pressure && b in connected) continue
            val q = quarantineUntil[b]
            if (q != null && now < q) continue
            val lt = lastBundleTrim[b]
            if (lt != null && now - lt < 180_000L) continue
            candidates.add(Pair(b, fp))
        }
        val picked = candidates.sortedByDescending { it.second }.take(if (pressure) 10 else 8).map { it.first }
        if (picked.isEmpty()) {
            android.util.Log.i("mshmem", "bg-trim: no eligible bundles (avail=${lastAvailMb}M, candidates=${foot.size})")
            return
        }

        val shCmd = picked.joinToString("; ") { "aa force-stop $it >/dev/null 2>&1" }
        val rr = Store.shell(c, id, shCmd, 25, 8192)
        synchronized(lock) {
            for (b in picked) {
                val prev = lastBundleTrim[b] ?: 0L
                if (now - prev > 900_000L) bundleStrikes[b] = 0
                val sc = (bundleStrikes[b] ?: 0) + 1
                bundleStrikes[b] = sc
                if (sc >= 4) quarantineUntil[b] = now + 900_000L
                lastBundleTrim[b] = now
            }
        }
        android.util.Log.i("mshmem", "bg-trim mode=${if (pressure) "P" else "B"} n=${picked.size} (${picked.joinToString(",")}) estMB=${picked.sumOf { foot[it] ?: 0 }} code=${rr.code} avail=${lastAvailMb}M")
    }

    private fun isProtected(b: String): Boolean =
        b.startsWith("com.ohos.sceneboard") ||
        b.startsWith("com.huawei.hmos.inputmethod") ||
        b.startsWith("com.ohos.powerdialog") ||
        b.contains("notification") ||
        b.contains("systemui")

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
            val kb = l.substring(l.indexOf(':') + 1).filter { it.isDigit() }.toLongOrNull() ?: 0L
            return kb / 1024
        }
        return 0L
    }

    companion object {
        private val SAFE_BUNDLE = Regex("[A-Za-z0-9_.]+")
    }
}
