package moe.n4tsu.ash

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Optional Shizuku bridge (non-root ADB mode; uses RikkaApps/Shizuku-API with HSSkyBoy/Shizuku as the design reference and recommended version). */
object ShizukuBridge {
    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val SHIZUKU_URL = "https://github.com/HSSkyBoy/Shizuku"
    private const val REQ_CODE = 0x5348

    enum class Status { NOT_INSTALLED, NOT_RUNNING, NEEDS_PERMISSION, READY }
    data class CmdResult(val code: Int, val output: String)

    @Volatile private var app: Context? = null
    @Volatile private var primary = false
    @Volatile private var initialized = false
    @Volatile private var service: IPrivilegedService? = null
    @Volatile private var binding: CountDownLatch? = null
    private val lock = Any()

    /** Incremented whenever binder or permission state changes so Compose pages recompose. */
    var version by mutableIntStateOf(0)
        private set

    private val receivedListener = Shizuku.OnBinderReceivedListener { bump() }
    private val deadListener = Shizuku.OnBinderDeadListener {
        synchronized(lock) { service = null }
        bump()
    }
    private val permListener = Shizuku.OnRequestPermissionResultListener { code, _ ->
        if (code == REQ_CODE) bump()
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            synchronized(lock) {
                service = if (binder != null && binder.pingBinder()) IPrivilegedService.Stub.asInterface(binder) else null
                binding?.countDown()
                binding = null
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                service = null
                binding?.countDown()
                binding = null
            }
        }
    }

    private fun bump() {
        try { version++ } catch (_: Throwable) { }
    }

    @JvmStatic fun init(context: Context, isPrimary: Boolean) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            initialized = true
            app = context.applicationContext
            primary = isPrimary
            try {
                Shizuku.addBinderReceivedListenerSticky(receivedListener)
                Shizuku.addBinderDeadListener(deadListener)
                Shizuku.addRequestPermissionResultListener(permListener)
            } catch (e: Throwable) {
                android.util.Log.w("msh", "shizuku init: $e")
            }
        }
    }

    @JvmStatic fun refresh(context: Context) {
        if (!primary) {
            try {
                if (!Shizuku.pingBinder() && isInstalled(context)) {
                    ShizukuProvider.requestBinderForNonProviderProcess(context)
                }
            } catch (e: Throwable) {
                android.util.Log.w("msh", "shizuku refresh: $e")
            }
        }
        bump()
    }

    @JvmStatic fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0) != null
    } catch (_: Throwable) {
        false
    }

    @JvmStatic fun status(context: Context): Status = try {
        if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) Status.READY else Status.NEEDS_PERMISSION
        } else if (isInstalled(context)) {
            Status.NOT_RUNNING
        } else {
            Status.NOT_INSTALLED
        }
    } catch (_: Throwable) {
        if (isInstalled(context)) Status.NOT_RUNNING else Status.NOT_INSTALLED
    }

    @JvmStatic fun isReady(): Boolean = try {
        Shizuku.pingBinder() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    @JvmStatic fun requestPermission() {
        try {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(REQ_CODE)
            }
        } catch (e: Throwable) {
            android.util.Log.w("msh", "shizuku requestPermission: $e")
        }
    }

    @JvmStatic fun openShizuku(context: Context) {
        val launch = try { context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG) } catch (_: Throwable) { null }
        val intent = launch ?: Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_URL))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { context.startActivity(intent) } catch (e: Throwable) { android.util.Log.w("msh", "openShizuku: $e") }
    }

    private fun ensureService(): IPrivilegedService? {
        if (!isReady()) return null
        val ctx = app ?: return null
        val latch: CountDownLatch
        synchronized(lock) {
            val cur = service
            if (cur != null && cur.asBinder().pingBinder()) return cur
            service = null
            val existing = binding
            if (existing != null) {
                latch = existing
            } else {
                latch = CountDownLatch(1)
                binding = latch
                val vc = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode.toInt() } catch (_: Throwable) { 1 }
                val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, PrivilegedService::class.java.name))
                    .daemon(false)
                    .processNameSuffix("shizuku")
                    .debuggable(false)
                    .version(vc)
                try {
                    Shizuku.bindUserService(args, conn)
                } catch (e: Throwable) {
                    binding = null
                    android.util.Log.w("msh", "shizuku bindUserService: $e")
                    return null
                }
            }
        }
        try { latch.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        synchronized(lock) { return service }
    }

    @JvmStatic fun cmdWifi(vararg args: String): CmdResult? {
        val svc = ensureService() ?: return null
        return try {
            val raw = svc.execWifi(args) ?: return null
            val nl = raw.indexOf('\n')
            val code = (if (nl >= 0) raw.substring(0, nl) else raw).trim().toIntOrNull() ?: -1
            val out = if (nl >= 0) raw.substring(nl + 1) else ""
            CmdResult(code, out)
        } catch (e: Throwable) {
            android.util.Log.w("msh", "shizuku cmdWifi: $e")
            synchronized(lock) { service = null }
            null
        }
    }

    @JvmStatic fun unbind() {
        val ctx = app ?: return
        synchronized(lock) {
            if (service == null && binding == null) return
            service = null
            binding?.countDown()
            binding = null
        }
        try {
            if (Shizuku.pingBinder()) {
                val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, PrivilegedService::class.java.name))
                    .processNameSuffix("shizuku")
                Shizuku.unbindUserService(args, conn, true)
            }
        } catch (_: Throwable) { }
    }
}
