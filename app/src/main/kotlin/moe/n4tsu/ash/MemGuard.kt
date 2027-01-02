package moe.n4tsu.ash

import android.content.Context
import android.os.SystemClock
import droidmony.Fleet
import droidmony.Settings
import java.io.File

/**
 * Single-exit memory guard for HarmonyOS bundles on a rootless Android host:
 * - Cleans only through HarmonyOS' own `aa force-stop` (never SIGKILL, which AppMS treats as a crash).
 * - Protects desktop, keyboard, foreground apps, UI-extension hosts, isKeepAlive/persistent bundles
 *   (AppMS refuses force-stop with 10106402 anyway), non-ready bundles, bundles with a process started
 *   less than 30 s ago, locked task cards (`lockedState`), and `Connections > 0` bundles on non-critical passes.
 * - Pressure is physical RAM scarcity (MemAvailable < 2.5 GB), or swap approaching ColorOS lmkd's 90% red line
 *   (`swap_util_max=90`, so >=86% alone or >=80% together with MemAvailable < 3.2 GB). Daily ZRAM steady state of
 *   ~75–85% from Android's own cached apps is left to kswapd.
 * - Small batches (2 bundles, 1 s apart) re-read `/proc/meminfo` between batches and stop on per-dimension
 *   hysteresis recovery; sliding-window attempt cap (<=6 per 10 s) and frequent-kill quarantine (>=3 in 10 min
 *   -> 20 min) prevent kill-relaunch grinders; empty/ineffective passes back off cooldown (emergencies bypass it).
 * - Mission-card fallback (only when pressure is critical) is ordered by last-observed foreground time
 *   (`lastFgSeen` learned from `fg` in existing `aa dump` passes — `aa dump -l` `start time` is ability creation
 *   time, not last-use time), with a 120 s recently-foreground shield; 30 s new-process bundles shield all tiers.
 * - Continuous-open bursts (`young.size` >= 5 / 10 / 15 bundles with a process started <30 s ago) prioritize
 *   non-card bundles and hold mission cards to a stricter emergency line. Ineffective passes back off up to
 *   3 min and pause card fallback; emergencies always bypass backoff.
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
    private var nextCooldownMs = 25_000L
    private var emptyStreak = 0
    private var noGainStreak = 0
    private var lastPassOk = false
    private var trimming = false
    private val lastBundleTrim = HashMap<String, Long>()
    private val quarantineUntil = HashMap<String, Long>()
    private val killHist = HashMap<String, ArrayList<Long>>()
    private val killWindow = ArrayList<Long>()
    private val lastFgSeen = HashMap<String, Long>()
    private val lastKillAt = HashMap<String, Long>()
    private val pidsAtKill = HashMap<String, Set<Int>>()
    private val abilityFirstSeen = HashMap<Long, Long>()

    fun tick(c: Context, id: String, run: File, booted: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt >= 5000L) {
            lastAt = now
            try { pass(run) } catch (e: Exception) { android.util.Log.w("mshmem", "pass", e) }
        }
        val conf = try { Store.conf(c, id) } catch (e: Exception) { null }
        if (conf == null || !conf.on(Settings.MEM_TRIM)) return
        var trigAvail = false
        var trigSwap = false
        var pauseCards = false
        synchronized(lock) {
            if (!booted) { bootedAt = 0L; nextCooldownMs = 25_000L; emptyStreak = 0; noGainStreak = 0; lastPassOk = false; return }
            if (bootedAt == 0L) bootedAt = now
            if (trimming) return
            if (now - bootedAt < 25_000L) return
            trigAvail = lastAvailMb in 1..2500
            val swapAlone = lastSwapPct >= 86L
            val swapJoint = lastSwapPct >= 80L && lastAvailMb in 1..3200
            if (!trigAvail && !swapAlone && !swapJoint) {
                if (nextCooldownMs != 25_000L || emptyStreak != 0 || noGainStreak != 0) {
                    nextCooldownMs = 25_000L; emptyStreak = 0; noGainStreak = 0
                }
                lastPassOk = false
                return
            }
            val cd = when {
                lastAvailMb in 1..1350 -> minOf(nextCooldownMs, 15_000L)
                lastSwapPct >= 86L && lastPassOk -> minOf(nextCooldownMs, 15_000L)
                else -> nextCooldownMs
            }
            if (now - lastTrimAt < cd) return
            lastTrimAt = now
            trimming = true
            trigSwap = swapAlone || swapJoint
            pauseCards = noGainStreak >= 1
        }
        val t = Thread({
            try { doTrim(c, id, trigAvail, trigSwap, pauseCards) } catch (e: Exception) { android.util.Log.w("mshmem", "trim", e) }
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

    private fun doTrim(c: Context, id: String, trigAvail: Boolean, trigSwap: Boolean, pauseCards: Boolean) {
        val r = Store.shell(c, id, "aa dump -a 2>/dev/null; echo __R_SEP__; aa dump -r 2>/dev/null; echo __M_SEP__; aa dump -l 2>/dev/null", 18, 2 shl 20)
        val txt = r.text
        if (r.code != 0 || !txt.contains("__R_SEP__") || !txt.contains("__M_SEP__")) {
            android.util.Log.i("mshmem", "bg-trim skip: shell failed code=${r.code}")
            synchronized(lock) { lastTrimAt = SystemClock.elapsedRealtime(); nextCooldownMs = 30_000L; lastPassOk = false }
            return
        }
        val parts = txt.split("__R_SEP__", limit = 2)
        val aPart = parts[0]
        val parts2 = parts[1].split("__M_SEP__", limit = 2)
        val rPart = parts2[0]
        val lPart = parts2.getOrElse(1) { "" }
        if (!aPart.contains("current mission lists") || !aPart.contains("AbilityRecord ID #") || !rPart.contains("AppRunningRecord")) {
            android.util.Log.i("mshmem", "bg-trim skip: incomplete aa dump")
            synchronized(lock) { lastPassOk = false }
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
            synchronized(lock) { lastPassOk = false }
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

        val upSec = Store.read(File("/proc/uptime")).trim().substringBefore(' ').toDoubleOrNull() ?: 0.0
        val hz = try { android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK).coerceAtLeast(1L) } catch (e: Throwable) { 100L }
        val foot = HashMap<String, Long>()
        val anonMb = HashMap<String, Long>()
        val swapMb = HashMap<String, Long>()
        val young = HashSet<String>()
        val pidsByB = HashMap<String, HashSet<Int>>()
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
            pidsByB.getOrPut(base) { HashSet() }.add(pid)
            if (upSec > 0.0 && processAgeSec(pid, upSec, hz)?.let { it < 30.0 } == true) young.add(base)
            if (pid in uiextPids || pid in fgPids) fg.add(base) else {
                foot[base] = (foot[base] ?: 0L) + s[1] + s[3]
                anonMb[base] = (anonMb[base] ?: 0L) + s[1]
                swapMb[base] = (swapMb[base] ?: 0L) + s[3]
            }
        }

        val startMi = Store.read(File("/proc/meminfo"))
        val startAvail = fieldMb(startMi, "MemAvailable")
        val startSwapPct = run {
            val sf = fieldMb(startMi, "SwapFree"); val st = fieldMb(startMi, "SwapTotal")
            if (st > 0L) (st - sf) * 100L / st else 0L
        }

        val nowFg = SystemClock.elapsedRealtime()
        for (b in fg) lastFgSeen[b] = nowFg
        lastFgSeen.entries.removeAll { nowFg - it.value > 1_800_000L }

        var respawnQ = 0
        val killIt = lastKillAt.entries.iterator()
        while (killIt.hasNext()) {
            val e = killIt.next()
            val b = e.key
            if (nowFg - e.value > 600_000L) { killIt.remove(); pidsAtKill.remove(b); continue }
            val oldPids = pidsAtKill[b] ?: emptySet()
            val nowPids = pidsByB[b]
            if (nowPids != null && nowPids.any { it !in oldPids }) {
                killIt.remove()
                pidsAtKill.remove(b)
                val until = nowFg + 1_200_000L
                if (until > (quarantineUntil[b] ?: 0L)) quarantineUntil[b] = until
                respawnQ++
                android.util.Log.i("mshmem", "respawn-quarantine b=$b")
            }
        }

        val abRe = Regex("AbilityRecord ID #(\\d+)")
        for (m in abRe.findAll(aPart + lPart)) {
            val idv = m.groupValues[1].toLongOrNull() ?: continue
            if (!abilityFirstSeen.containsKey(idv)) abilityFirstSeen[idv] = nowFg
        }
        abilityFirstSeen.entries.removeAll { nowFg - it.value > 60_000L }
        val recentAb = abilityFirstSeen.count { nowFg - it.value <= 30_000L }

        val nonMissionOrder = ArrayList<String>()
        val mTmp = ArrayList<Pair<String, Long>>()
        for (b in foot.keys) {
            if (b in fg || b in keepAlive || b in nonReady || b in young || isProtected(b) || b in lockedMissions) continue
            if (b in missions) mTmp.add(Pair(b, missionStart[b] ?: 0L)) else nonMissionOrder.add(b)
        }
        val nonMissionSorted = nonMissionOrder.sortedByDescending { 2L * (swapMb[it] ?: 0L) + (anonMb[it] ?: 0L) }
        val missionSorted = mTmp.sortedWith(compareBy<Pair<String, Long>>({ lastFgSeen[it.first] ?: 0L }, { it.second })).map { it.first }
        val burstCount = maxOf(young.size, recentAb)
        val burstLaunches = burstCount
        val burstTier = when {
            burstCount >= 15 -> 3
            burstCount >= 10 -> 2
            burstCount >= 5 -> 1
            else -> 0
        }

        fun eligible(b: String, critNow: Boolean, ultraCrit: Boolean, missionAllowed: Boolean, nowMs: Long): Boolean {
            if (b in fg || b in keepAlive || b in nonReady || b in young || b in lockedMissions) return false
            if (b in connected && !critNow) return false
            if (b in missions) {
                if (!missionAllowed) return false
                val lf = lastFgSeen[b] ?: 0L
                if (!ultraCrit && lf > 0L && nowMs - lf < 120_000L) return false
            }
            val q = quarantineUntil[b]
            if (q != null && nowMs < q) return false
            val lt = lastBundleTrim[b]
            val cool = if (ultraCrit) 30_000L else if (critNow) 60_000L else 120_000L
            if (lt != null && nowMs - lt < cool) return false
            return true
        }

        var triedN = 0
        var okN = 0
        var okMB = 0L
        var missionTried = 0
        var freqQ = 0
        var sawCrit = false
        var reason = "done"
        val used = HashSet<String>()
        val okSwapLine = if (startSwapPct >= 86L) 82L else 77L
        while (triedN < (if (pauseCards) 4 else if (sawCrit) 24 else 12)) {
            val mi = Store.read(File("/proc/meminfo"))
            val liveAvail = fieldMb(mi, "MemAvailable")
            val liveSf = fieldMb(mi, "SwapFree"); val liveSt = fieldMb(mi, "SwapTotal")
            val liveSwap = if (liveSt > 0L) (liveSt - liveSf) * 100L / liveSt else 0L
            val okAvail = liveAvail >= 2900L
            val okSwap = liveSwap <= okSwapLine
            val recovered = when {
                trigAvail && trigSwap -> (liveAvail >= 2900L && liveSwap < 88L) || liveAvail >= 3200L || (okSwap && liveAvail >= 2500L)
                trigAvail -> okAvail
                else -> okSwap && liveAvail >= 2300L
            }
            if (recovered) {
                reason = "recovered"
                break
            }
            val critNow = (liveAvail in 1..1350) || (liveSwap >= 97L && liveAvail in 1..1500L)
            val ultraCrit = (liveAvail in 1..1000) || (liveSwap >= 98L && liveAvail in 1..1300L)
            val burstCrit = (liveAvail in 1..1200) || (liveSwap >= 97L && liveAvail in 1..1350L)
            val missionAllowed = when {
                ultraCrit -> true
                pauseCards -> false
                burstTier > 0 -> burstCrit
                else -> critNow
            }
            if (critNow) sawCrit = true
            val tLoop = SystemClock.elapsedRealtime()
            val rateLimited = synchronized(lock) {
                killWindow.removeAll { tLoop - it >= 10_000L }
                killWindow.size >= 6
            }
            if (rateLimited) { reason = "rate-cap"; break }
            val nowMs = SystemClock.elapsedRealtime()
            val batchCap = synchronized(lock) { minOf(2, 6 - killWindow.size) }
            val batch = ArrayList<String>()
            val pool = if (missionAllowed) nonMissionSorted + missionSorted else nonMissionSorted
            for (b in pool) {
                if (used.contains(b)) continue
                if (!eligible(b, critNow, ultraCrit, missionAllowed, nowMs)) continue
                batch.add(b)
                if (batch.size >= batchCap) break
            }
            if (batch.isEmpty()) { reason = if (triedN == 0) "no-eligible" else "candidates-exhausted"; break }
            for (b in batch) { used.add(b); triedN++ }
            for (b in batch) pidsAtKill[b] = pidsByB[b]?.toSet() ?: emptySet()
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
            for (i in 0 until mbCnt) {
                val b = batch[i]
                val txtB = segs[i].toString()
                lastBundleTrim[b] = tNow
                synchronized(lock) { killWindow.add(tNow) }
                if (b in missions) missionTried++
                if (txtB.contains("force stop process successfully") && !txtB.contains("failed") && !txtB.contains("Error Code")) {
                    okN++
                    okMB += (foot[b] ?: 0L)
                    lastKillAt[b] = tNow
                    val hist = killHist.getOrPut(b) { ArrayList() }
                    hist.removeAll { tNow - it >= 600_000L }
                    hist.add(tNow)
                    if (hist.size >= 3) {
                        quarantineUntil[b] = tNow + 1_200_000L
                        freqQ++
                        android.util.Log.i("mshmem", "freq-quarantine b=$b n=${hist.size}")
                    }
                } else if (txtB.contains("10106402") || txtB.contains("10104002")) {
                    quarantineUntil[b] = tNow + 900_000L
                }
            }
            Thread.sleep(1000)
        }
        val endMi = Store.read(File("/proc/meminfo"))
        val endAvail = fieldMb(endMi, "MemAvailable")
        val endSf = fieldMb(endMi, "SwapFree"); val endSt = fieldMb(endMi, "SwapTotal")
        val endSwap = if (endSt > 0L) (endSt - endSf) * 100L / endSt else 0L
        synchronized(lock) {
            when {
                triedN == 0 || okN == 0 -> {
                    emptyStreak++
                    noGainStreak = 0
                    nextCooldownMs = minOf(180_000L, 45_000L * emptyStreak)
                }
                okN >= 2 && endAvail <= startAvail && endSwap >= startSwapPct -> {
                    noGainStreak++
                    emptyStreak = 0
                    nextCooldownMs = if (noGainStreak >= 2) 180_000L else 35_000L
                }
                else -> {
                    emptyStreak = 0
                    noGainStreak = 0
                    nextCooldownMs = 25_000L
                }
            }
            lastPassOk = okN > 0
        }
        android.util.Log.i("mshmem", "bg-trim mode=P why=$reason avail=${startAvail}M->${endAvail}M swap=${startSwapPct}%->${endSwap}% tried=$triedN ok=$okN missionTried=$missionTried estOKMB=$okMB freqQ=$freqQ burst=$burstTier bL=$burstLaunches rq=$respawnQ")
    }

    private fun processAgeSec(pid: Int, upSec: Double, hz: Long): Double? {
        return try {
            val s = File("/proc/$pid/stat").readText()
            val rp = s.lastIndexOf(')')
            if (rp < 0) return null
            val fields = s.substring(rp + 1).trim().split(Regex("\\s+"))
            val ticks = fields.getOrNull(19)?.toLongOrNull() ?: return null
            val startSec = ticks.toDouble() / hz.toDouble()
            val age = upSec - startSec
            if (age < -1.0) null else age
        } catch (e: Exception) { null }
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
