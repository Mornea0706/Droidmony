package moe.n4tsu.ash;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Shizuku UserService: runs in Shizuku's shell (ADB) process and exposes a narrow, argument-safe `cmd wifi` bridge. */
public class PrivilegedService extends IPrivilegedService.Stub {
  private static final Set<String> ALLOWED_WIFI_SUBCOMMANDS = Set.of(
      "start-scan", "list-scan-results", "list-networks", "connect-network", "forget-network", "set-wifi-enabled", "status");
  private static final int MAX_OUT = 65536;

  public PrivilegedService() { }
  public PrivilegedService(Context context) { }

  @Override public void destroy() { System.exit(0); }
  @Override public void exit() { System.exit(0); }

  @Override public String execWifi(String[] args) {
    if (args == null || args.length == 0 || args.length > 16) return "-1\ninvalid args";
    String sub = args[0];
    if (sub == null || !ALLOWED_WIFI_SUBCOMMANDS.contains(sub)) return "-1\ndisallowed subcommand";
    ArrayList<String> cmd = new ArrayList<>(args.length + 2);
    cmd.add("/system/bin/cmd");
    cmd.add("wifi");
    for (String a : args) cmd.add(a == null ? "" : a);
    Process p = null;
    try {
      p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      InputStream in = p.getInputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = in.read(buf)) >= 0) {
        if (out.size() < MAX_OUT) out.write(buf, 0, Math.min(n, MAX_OUT - out.size()));
      }
      if (!p.waitFor(12, TimeUnit.SECONDS)) {
        p.destroyForcibly();
        return "-2\ntimeout";
      }
      return p.exitValue() + "\n" + out.toString(StandardCharsets.UTF_8.name());
    } catch (Exception e) {
      if (p != null) p.destroyForcibly();
      return "-3\n" + e;
    }
  }
}
