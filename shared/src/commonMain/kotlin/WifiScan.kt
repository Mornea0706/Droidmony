package droidmony

/** Formats Wi-Fi scan results for /dev/msh/wifi_scan and parses Android's `cmd wifi` outputs. */
object WifiScan {
    const val MAX_APS = 64

    data class Ap(val ssid: String, val bssid: String, val freq: Int, val rssi: Int, val sec: Int, val std: Int)
    data class SavedNet(val id: Int, val ssid: String, val sec: String)

    /** True when HarmonyOS should see real nearby Wi-Fi networks rather than a spoofed/forced network mode. */
    fun live(s: Settings): Boolean {
        val m = s[Settings.NET]
        return (m.isEmpty() || m == "auto") && s[Settings.WIFI].isEmpty()
    }

    /** Maps 802.11 capability flags (from ScanResult.capabilities or `cmd wifi list-scan-results`) to Android security type codes. */
    fun secFromFlags(flags: String): Int {
        val f = flags.uppercase()
        return when {
            "SAE" in f -> 4
            "OWE" in f -> 6
            "EAP" in f -> 3
            "PSK" in f || "WPA" in f -> 2
            "WEP" in f -> 1
            else -> 0
        }
    }

    /** Security argument for `cmd wifi connect-network <ssid> <sec> [psk]`. */
    fun cmdSecArg(sec: Int): String = when (sec) {
        0 -> "open"
        6 -> "owe"
        4 -> "wpa3"
        else -> "wpa2"
    }

    /** Sanitizes, deduplicates by BSSID (keeping strongest RSSI), sorts descending by RSSI, and formats for /dev/msh/wifi_scan. */
    fun formatScan(aps: List<Ap>): String {
        val best = LinkedHashMap<String, Ap>()
        for (a in aps) {
            val ssid = a.ssid.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
            if (ssid.isEmpty() || ssid.encodeToByteArray().size > 32) continue
            if (a.freq <= 0) continue
            val bssid = a.bssid.lowercase().trim()
            if (!BSSID_RE.matches(bssid)) continue
            val rssi = if (a.rssi >= 0 || a.rssi < -120) -60 else a.rssi
            val clean = Ap(ssid, bssid, a.freq, rssi, a.sec, a.std)
            val prev = best[bssid]
            if (prev == null || clean.rssi > prev.rssi) best[bssid] = clean
        }
        val sb = StringBuilder()
        for (a in best.values.sortedByDescending { it.rssi }.take(MAX_APS)) {
            sb.append(a.bssid).append('\t').append(a.freq).append('\t').append(a.rssi).append('\t')
                .append(a.sec).append('\t').append(a.std).append('\t').append(a.ssid).append('\n')
        }
        return sb.toString()
    }

    /** Parses `cmd wifi list-scan-results` lines: `BSSID  Frequency  RSSI  Age(sec)  SSID  Flags`. */
    fun parseCmdScanResults(output: String): List<Ap> {
        val out = ArrayList<Ap>()
        for (raw in output.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("BSSID")) continue
            val m = SCAN_LINE_RE.matchEntire(line) ?: continue
            val bssid = m.groupValues[1].lowercase()
            val freq = m.groupValues[2].toIntOrNull() ?: continue
            val rssi = m.groupValues[3].toIntOrNull() ?: -60
            val rest = m.groupValues[5].trim()
            val flagStart = rest.indexOf('[')
            val ssid: String
            val flags: String
            if (flagStart >= 0) {
                ssid = rest.substring(0, flagStart).trim()
                flags = rest.substring(flagStart)
            } else {
                ssid = rest
                flags = ""
            }
            if (ssid.isEmpty()) continue
            val std = if (freq >= 5945) 6 else if (freq >= 5000) 5 else 4
            out += Ap(ssid, bssid, freq, rssi, secFromFlags(flags), std)
        }
        return out
    }

    /** Parses `cmd wifi list-networks` lines: `Network Id  SSID  Security type`. */
    fun parseCmdNetworks(output: String): List<SavedNet> {
        val out = ArrayList<SavedNet>()
        for (raw in output.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("Network") || line.startsWith("No ")) continue
            val m = NET_LINE_RE.matchEntire(line) ?: continue
            val id = m.groupValues[1].toIntOrNull() ?: continue
            val rest = m.groupValues[2].trim()
            val sep = rest.lastIndexOf("  ")
            if (sep > 0) {
                out += SavedNet(id, rest.substring(0, sep).trim(), rest.substring(sep).trim())
            } else {
                val sp = rest.lastIndexOf(' ')
                if (sp > 0) out += SavedNet(id, rest.substring(0, sp).trim(), rest.substring(sp + 1).trim())
            }
        }
        return out
    }

    private val BSSID_RE = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
    private val SCAN_LINE_RE = Regex("^([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})\\s+(\\d+)\\s+(-?\\d+)\\s+(\\S+)\\s+(.+)$")
    private val NET_LINE_RE = Regex("^(\\d+)\\s+(.+)$")
}
