package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import droidmony.Fleet
import droidmony.Settings
import java.io.File

/**
 * Keeps HarmonyOS idle background/preloaded bundles from starving Android into killing
 * launcher or this app, while never fighting AppMS:
 * - Cleans only through HarmonyOS' own `aa force-stop` (never SIGKILL, which AppMS treats as a crash).
 * - Protects desktop, keyboard, truly foreground apps (not recents-only task cards), UI-extension hosts,
 *   isKeepAlive bundles, non-ready bundles, and bundles with active connections (on gentle passes only).
 * - Pressure triggers on low MemAvailable OR high swap usage (before ColorOS lmkd's 90% swap limit).
 * - Aborts a trim pass entirely if `aa dump` output is missing or malformed.
 * - Keeps a tiny meminfo-only snapshot in run/memdiag without fd walks or periodic logcat spam.
 */
class MemGuard {
    private var lastAt = 0L
    private var lastAvailMb = 4000L
    private var lastSwapPct = 0L
    private val lock = Any()
    private var bootedAt = 0L
    private var lastTrimAt = 0L
    private var lastPassEmpty = false
    private var bootTrimDone = false
    private var trimming = false
    private val lastBundleTrim = HashMap<String, Long>()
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
            if (!booted) { bootedAt = 0L; bootTrimDone = false; lastPassEmpty = false; return }
            if (bootedAt == 0L) bootedAt = now
            if (trimming) return
            if (now - bootedAt < 25_000L) return
            val cooldown = if (lastPassEmpty) 60_000L else 20_000L
            if (now - lastTrimAt < cooldown) return
            val pressure = (lastAvailMb in 1..2800) || (lastSwapPct >= 58L)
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

    private fun pass(run: File) {
        val mi = Store.read(File("/proc/meminfo"))
        val avail = fieldMb(mi, "MemAvailable")
        val swapFree = fieldMb(mi, "SwapFree")
        val swapTotal = fieldMb(mi, "SwapTotal")
        val swapPct = if (swapTotal > 0L) ((swapTotal - swapFree) * 100L) / swapTotal else 0L
        lastAvailMb = avail
        lastSwapPct = swapPct
        val gpu = fieldMb(mi, "GPUTotalUsed")
        val ion = fieldMb(mi, "IonTotalUsed")
        val line = "avail=${avail}M swapFree=${swapFree}M swapPct=${swapPct}% gpu=${gpu}M ion=${ion}M"
        try { Store.write(File(run, "memdiag"), line + "\n") } catch (e: Exception) { }
    }

    private fun doTrim(c: Context, id: String, pressure: Boolean) {
        val r = Store.shell(c, id, "aa dump -a 2>/dev/null; echo __R_SEP__; aa dump -r 2>/dev/null; echo __M_SEP__; aa dump -l 2>/dev/null", 18, 2 shl 20)
        val txt = r.text
        if (r.code != 0 || !txt.contains("__R_SEP__") || !txt.contains("__M_SEP__")) {
            android.util.Log.i("mshmem", "bg-trim skip: shell failed code=${r.code}")
            return
        }
        val parts = txt.split("__R_SEP__", limit = 2)
        val aPart = parts[0]
        val parts2 = parts[1].split("__M_SEP__", limit = 2)
        val rPart = parts2[0]
        val lPart = parts2.getOrElse(1) { "" }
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

        // `aa force-stop` needs a bundle name, never a process name (`bundle:ability` or `bundle.1`).
        // Seed with ground-truth bundle names from aa dump -a, then map process names to the longest matching bundle.
        val knownBundles = HashSet<String>()
        for (m in bRe.findAll(aPart)) {
            val b = m.groupValues[1]
            if (SAFE_BUNDLE.matches(b) && b.contains('.')) knownBundles.add(b)
        }
        val missions = HashSet<String>()
        if (lPart.contains("mission lists")) {
            for (m in bRe.findAll(lPart)) {
                val b = m.groupValues[1]
                if (SAFE_BUNDLE.matches(b) && b.contains('.')) {
                    missions.add(b)
                    knownBundles.add(b)
                }
            }
        }
        if (lPart.isBlank() || (!lPart.contains("mission lists") && lPart.contains("error"))) {
            android.util.Log.i("mshmem", "bg-trim skip: mission list unavailable")
            return
        }

        val nmRe = Regex("process name \\[([^\\]]+)\\]")
        val stRe = Regex("state #(\\S+)")
        val pidRe = Regex("pid #(\\d+)")
        val prRe = Regex("AppRunningRecord ID #[\\s\\S]*?(?=^\\s*AppRunningRecord ID #|\\z)", RegexOption.MULTILINE)
        for (m in prRe.findAll(rPart)) {
            val seg = m.value
            val nm = nmRe.find(seg)?.groupValues?.get(1) ?: continue
            var b = mapBundle(nm, knownBundles)
            if (b == null) {
                val cand = nm.substringBefore(':').replace(NUM_SUFFIX, "")
                if (SAFE_BUNDLE.matches(cand) && cand.contains('.')) {
                    knownBundles.add(cand)
                    b = cand
                }
            }
            if (b == null) continue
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
        for (name in (File("/proc").list() ?: emptyArray())) {
            if (name.isEmpty() || !name[0].isDigit()) continue
            val pid = name.toIntOrNull() ?: continue
            val cmd = try { File("/proc/$name/cmdline").readText() } catch (e: Exception) { continue }
            if (cmd.isEmpty() || Fleet.runtimeRoot(cmd).isNullOrEmpty()) continue
            val w = cmd.split('\u0000')
            if (w.getOrNull(2)?.endsWith("/appspawn") != true) continue
            val base = mapBundle(w.getOrNull(3).orEmpty(), knownBundles) ?: continue
            if (!SAFE_BUNDLE.matches(base)) continue
            val s = readSmall("/proc/$pid/status") ?: continue
            if (pid in uiextPids || pid in fgPids) fg.add(base) else foot[base] = (foot[base] ?: 0) + (s[1] + s[3]).toInt()
        }

        val now = SystemClock.elapsedRealtime()
        val candidates = ArrayList<Pair<String, Int>>()
        for ((b, fp) in foot) {
            if (b in fg || b in missions || b in keepAlive || b in nonReady) continue
            if (isProtected(b)) continue
            if (!pressure && b in connected) continue
            val q = quarantineUntil[b]
            if (q != null && now < q) continue
            val lt = lastBundleTrim[b]
            if (lt != null && now - lt < 180_000L) continue
            candidates.add(Pair(b, fp))
        }
        val picked = candidates.sortedByDescending { it.second }.take(if (pressure) 10 else 8).map { it.first }
        synchronized(lock) { lastPassEmpty = picked.isEmpty() }
        if (picked.isEmpty()) {
            android.util.Log.i("mshmem", "bg-trim: no eligible bundles (avail=${lastAvailMb}M swap=${lastSwapPct}%, candidates=${foot.size}, mode=${if (pressure) "P" else "B"})")
            return
        }

        // `aa force-stop` exits 0 even on failure and Store.shell only reads stdout: capture `2>&1` per bundle
        // and verify the success text instead of trusting the shell exit code.
        val sh = StringBuilder()
        picked.forEachIndexed { i, b -> sh.append("echo __MG_S").append(i).append("__\naa force-stop ").append(b).append(" 2>&1\n") }
        sh.append("echo __MG_END__")
        val rr = Store.shell(c, id, sh.toString(), 45, 65536)
        val segs = Array(picked.size) { StringBuilder() }
        var cur = -1
        for (ln in rr.text.lineSequence()) {
            val t = ln.trim()
            if (t == "__MG_END__") { cur = -1; continue }
            if (t.startsWith("__MG_S") && t.endsWith("__")) {
                cur = t.removePrefix("__MG_S").removeSuffix("__").toIntOrNull() ?: -1
                if (cur !in picked.indices) cur = -1
                continue
            }
            if (cur in segs.indices) segs[cur].append(ln).append('\n')
        }
        var okN = 0
        val failB = ArrayList<String>()
        synchronized(lock) {
            for ((i, b) in picked.withIndex()) {
                val txt = segs[i].toString()
                lastBundleTrim[b] = now
                if (txt.contains("force stop process successfully") && !txt.contains("failed") && !txt.contains("Error Code")) {
                    okN++
                } else {
                    failB.add(b)
                    if (txt.contains("10106402") || txt.contains("10104002")) quarantineUntil[b] = now + 900_000L
                }
            }
        }
        android.util.Log.i("mshmem", "bg-trim mode=${if (pressure) "P" else "B"} n=${picked.size} ok=$okN fail=${failB.size}(${failB.take(4).joinToString(",")}) (${picked.joinToString(",")}) estMB=${picked.sumOf { foot[it] ?: 0 }} code=${rr.code} avail=${lastAvailMb}M")
    }

    private fun mapBundle(arg: String, bundles: Set<String>): String? {
        var best: String? = null
        for (kb in bundles) {
            val hit = arg == kb || arg.startsWith("$kb:") ||
                (arg.startsWith("$kb.") && kb.length + 1 < arg.length && arg[kb.length + 1].isDigit())
            if (hit && (best == null || kb.length > best!!.length)) best = kb
        }
        return best
    }

    private fun isProtected(b: String): Boolean =
        b.startsWith("com.ohos.sceneboard") ||
        b.startsWith("com.huawei.hmos.inputmethod") ||
        b.startsWith("com.ohos.powerdialog") ||
        b.contains("notification") ||
        b.contains("systemui")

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
        private val NUM_SUFFIX = Regex("\\.\\d+$")
    }
}
