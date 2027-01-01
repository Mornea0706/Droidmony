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
            val cooldown = if (lastPassEmpty) 45_000L else 25_000L
            if (now - lastTrimAt < cooldown) return
            val pressure = (lastAvailMb in 1..2500) || (lastSwapPct >= 62L)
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
        val lockedMissions = HashSet<String>()
        val missionStart = HashMap<String, Long>()
        if (lPart.isBlank() || (!lPart.contains("mission lists") && lPart.contains("error"))) {
            android.util.Log.i("mshmem", "bg-trim skip: mission list unavailable")
            return
        }
        var curLocked = false
        var curBundles = ArrayList<String>()
        var curStart = 0L
        val startRe = Regex("start time \\[(\\d+)\\]")
        val lockRe = Regex("lockedState #(\\d+)")
        fun flushMission() {
            for (b in curBundles) {
                missions.add(b)
                knownBundles.add(b)
                if (curLocked) lockedMissions.add(b)
                val prev = missionStart[b] ?: 0L
                if (curStart > prev) missionStart[b] = curStart
            }
            curBundles = ArrayList()
            curStart = 0L
        }
        for (ln in lPart.lineSequence()) {
            if (ln.contains("Mission ID #")) {
                flushMission()
                curLocked = lockRe.find(ln)?.groupValues?.get(1) == "1"
                continue
            }
            val bm = bRe.find(ln)
            if (bm != null) {
                val b = bm.groupValues[1]
                if (SAFE_BUNDLE.matches(b) && b.contains('.')) curBundles.add(b)
            }
            val sm = startRe.find(ln)
            if (sm != null) curStart = maxOf(curStart, sm.groupValues[1].toLongOrNull() ?: 0L)
        }
        flushMission()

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

        // Watermark-driven, priority-ordered, re-check between small batches (like a normal LMK):
        // non-mission bundles (largest footprint first) go first; mission cards go last (oldest start time first)
        // and are only eligible while live pressure is critical. Stop as soon as memory recovers.
        val startMi = Store.read(File("/proc/meminfo"))
        val startAvail = fieldMb(startMi, "MemAvailable")
        val startSwapPct = run {
            val sf = fieldMb(startMi, "SwapFree"); val st = fieldMb(startMi, "SwapTotal")
            if (st > 0L) (st - sf) * 100L / st else 0L
        }

        val nonMissionOrder = ArrayList<String>()
        val mTmp = ArrayList<Pair<String, Int>>()
        for ((b, fp) in foot) {
            if (b in fg || b in keepAlive || b in nonReady || isProtected(b) || b in lockedMissions) continue
            if (b in missions) mTmp.add(Pair(b, fp)) else nonMissionOrder.add(b)
        }
        val nonMissionSorted = nonMissionOrder.sortedByDescending { foot[it] ?: 0 }
        val missionSorted = mTmp.sortedBy { missionStart[it.first] ?: 0L }.map { it.first }

        fun eligible(b: String, critNow: Boolean, nowMs: Long): Boolean {
            if (b in fg || b in keepAlive || b in nonReady || b in lockedMissions) return false
            if (b in connected && !critNow) return false
            if (b in missions && !critNow) return false
            val q = quarantineUntil[b]
            if (q != null && nowMs < q) return false
            val lt = lastBundleTrim[b]
            val cool = if (critNow) 60_000L else 120_000L
            if (lt != null && nowMs - lt < cool) return false
            return true
        }

        var triedN = 0
        var okN = 0
        var okMB = 0L
        var missionTried = 0
        var reason = "done"
        val used = HashSet<String>()
        val maxTried = if (pressure) 30 else 8
        while (triedN < maxTried) {
            val mi = Store.read(File("/proc/meminfo"))
            val liveAvail = fieldMb(mi, "MemAvailable")
            val liveSf = fieldMb(mi, "SwapFree"); val liveSt = fieldMb(mi, "SwapTotal")
            val liveSwap = if (liveSt > 0L) (liveSt - liveSf) * 100L / liveSt else 0L
            if (pressure) {
                if (liveAvail >= 2850L && liveSwap <= 64L) { reason = "recovered"; break }
            }
            val critNow = (liveAvail in 1..1350) || liveSwap >= 85L
            val batch = ArrayList<String>()
            val pool = nonMissionSorted + if (critNow || !pressure) missionSorted else emptyList()
            for (b in pool) {
                if (used.contains(b)) continue
                if (!eligible(b, if (!pressure) false else critNow, SystemClock.elapsedRealtime())) continue
                batch.add(b)
                if (batch.size >= 3) break
            }
            if (batch.isEmpty()) { reason = if (triedN == 0) "no-eligible" else "candidates-exhausted"; break }
            for (b in batch) { used.add(b); triedN++ }
            val mbCnt = batch.size
            val sh = StringBuilder()
            batch.forEachIndexed { i, b -> sh.append("echo __MG_S").append(i).append("__\naa force-stop ").append(b).append(" 2>&1\n") }
            sh.append("echo __MG_END__")
            val rr = Store.shell(c, id, sh.toString(), 20, 16384)
            val segs = Array(mbCnt) { StringBuilder() }
            var cur = -1
            for (ln in rr.text.lineSequence()) {
                val t = ln.trim()
                if (t == "__MG_END__") { cur = -1; continue }
                if (t.startsWith("__MG_S") && t.endsWith("__")) {
                    cur = t.removePrefix("__MG_S").removeSuffix("__").toIntOrNull() ?: -1
                    if (cur !in 0 until mbCnt) cur = -1
                    continue
                }
                if (cur in 0 until mbCnt) segs[cur].append(ln).append('\n')
            }
            val tNow = SystemClock.elapsedRealtime()
            synchronized(lock) {
                for (i in 0 until mbCnt) {
                    val b = batch[i]
                    val txt = segs[i].toString()
                    lastBundleTrim[b] = tNow
                    if (b in missions) missionTried++
                    if (txt.contains("force stop process successfully") && !txt.contains("failed") && !txt.contains("Error Code")) {
                        okN++
                        okMB += (foot[b] ?: 0).toLong()
                    } else if (txt.contains("10106402") || txt.contains("10104002")) {
                        quarantineUntil[b] = tNow + 900_000L
                    }
                }
            }
            if (pressure) Thread.sleep(600)
        }
        synchronized(lock) { lastPassEmpty = triedN == 0 }
        val endMi = Store.read(File("/proc/meminfo"))
        val endAvail = fieldMb(endMi, "MemAvailable")
        val endSf = fieldMb(endMi, "SwapFree"); val endSt = fieldMb(endMi, "SwapTotal")
        val endSwap = if (endSt > 0L) (endSt - endSf) * 100L / endSt else 0L
        android.util.Log.i("mshmem", "bg-trim mode=${if (pressure) "P" else "B"} why=$reason avail=${startAvail}M->${endAvail}M swap=${startSwapPct}%->${endSwap}% tried=$triedN ok=$okN missionTried=$missionTried estOKMB=$okMB")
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
