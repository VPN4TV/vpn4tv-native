package com.vpn4tv.app

import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.getSystemService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import com.vpn4tv.app.bg.UpdateProfileWork
import com.vpn4tv.app.constant.Bugs
import com.vpn4tv.app.database.Settings
import com.vpn4tv.app.utils.AppLifecycleObserver
import com.vpn4tv.app.utils.NativeLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import com.vpn4tv.app.Application as BoxApplication

class Application : Application() {
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }

    override fun onCreate() {
        super.onCreate()
        // First thing: catch Java crashes from here on, and send the one from the previous launch (if any)
        // before the code that may crash again runs.
        com.vpn4tv.app.utils.JavaCrashReport.install(this)
        com.vpn4tv.app.utils.JavaCrashReport.uploadPrevious(this)
        // A report "Send to support" kept for want of a network goes now, if there is one.
        com.vpn4tv.app.utils.SupportReport.retryPendingLater(this)
        AppLifecycleObserver.register(this)

        // MUST run before any Room or Settings access: on first v5 boot we
        // wipe legacy Flutter state (including databases/) and that would
        // destroy a fresh Room DB created by Settings.ensureXrayPortBase().
        try {
            migrateLegacyProfiles()
        } catch (e: Throwable) {
            Log.e("Application", "migrateLegacyProfiles failed: ${e.message}", e)
        }
        // The last run's notes and core lines become the previous run's, before this run notes anything.
        try {
            com.vpn4tv.app.utils.SessionJournal.onLaunch(filesDir)
        } catch (e: Throwable) {
            Log.e("Application", "SessionJournal.onLaunch failed: ${e.message}", e)
        }

        // Early Settings/Room calls are wrapped individually — a
        // SQLiteCantOpenDatabaseException at this point (seen on 50016
        // with one user whose databases/ dir was in an unrecoverable
        // state) would otherwise kill the process via handleBindApplication
        // and the user would never reach the HomeScreen to retry.
        try {
            // Persist xray bridge port on first run so it stays stable across reads.
            Settings.ensureXrayPortBase()
        } catch (e: Throwable) {
            Log.e("Application", "Settings.ensureXrayPortBase failed: ${e.message}", e)
        }
        try {
            // Drop the global selectedServer key from older versions; per-profile keys take over.
            com.vpn4tv.app.ui.migrateLegacySelectedServer(this)
        } catch (e: Throwable) {
            Log.e("Application", "migrateLegacySelectedServer failed: ${e.message}", e)
        }
        try {
            // Data restored from a backup or the old phone: forget what was
            // true of the old device (connected, permissions asked) before
            // BootReceiver or a screen reads it.
            com.vpn4tv.app.bg.RestoredData.resetDeviceSettings(this)
        } catch (e: Throwable) {
            Log.e("Application", "RestoredData.resetDeviceSettings failed: ${e.message}", e)
        }
        try {
            // «Download the key now»: the key server's generation, asked for while the process lives.
            com.vpn4tv.app.bg.GenerationPoller.start(this)
        } catch (e: Throwable) {
            Log.e("Application", "GenerationPoller.start failed: ${e.message}", e)
        }

        // First launch of a new version code: bring the saved configs on disk
        // to the current generator's shape (5.4.0: bridge UDP and DNS stay in
        // the tunnel), local profiles included — they are never regenerated.
        // Off the main thread (Room, file I/O); BoxService waits for it before
        // it reads a profile. It never throws and always opens that gate.
        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO) {
            // After a restore, first the profiles' paths (the upgrade reads them).
            com.vpn4tv.app.bg.RestoredData.repointProfiles(this@Application)
            com.vpn4tv.app.bg.SavedConfigUpgrade.runIfVersionChanged()
        }

        // Why the previous process ended (Android 11+): logcat, and the system
        // ending it while it mattered goes to the crash host (ExitReasons).
        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO) {
            com.vpn4tv.app.utils.ExitReasons.record(this@Application, sessionBridges())
        }

        // Probe DNS servers on a background thread so by the time the
        // user taps Connect, we know which DoH/UDP server works on their
        // ISP. Results feed into BoxService (config rewrite) and
        // HwidService (subscription fetch fallback).
        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO) {
            com.vpn4tv.app.utils.DnsProber.probe()
        }

        // All storage init runs off main thread. mkdirs() + getExternalFilesDir()
        // can block on slow / broken storage; ANR reports on MY_PACKAGE_REPLACED
        // and SystemJobService broadcasts trace back to a slow Application.onCreate.
        // Sony BRAVIA VH2 skips external entirely (that device's external path
        // hangs File.mkdirs indefinitely — prior vc50303 boot-loop cluster);
        // any other device whose external storage does not answer in 10 s is
        // moved to internal storage for good (bg/CoreStorage).
        //
        // IMPORTANT: the FIRST Libbox.* call in the process triggers
        // go.Seq.<clinit> -> System.loadLibrary -> 70+ MB .so page-in plus
        // full Go runtime boot. On cheap TV flash that takes 10-20s; doing it
        // on the main thread was the root of the Application.onCreate /
        // BOOT_COMPLETED / setLocale ANR clusters on vc50326 (~40 reports/wk).
        // setLocale therefore runs HERE, first in this coroutine, not in
        // onCreate. Keep every first-touch of Libbox off the main thread.
        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO) {
          // From here to done() the process may end without a word (a core that gives up while it is loaded). Two such
          // starts in a row are reported now, before the third touches the core.
          com.vpn4tv.app.utils.CoreLoadMark.begin(this@Application, BuildConfig.VERSION_CODE)
          try {
            // libbox 1.14+ expects BCP-47 tags ("ru-RU"), not POSIX ("ru_RU").
            // Catch Throwable (not just Exception) — on Play-split misdelivery
            // (Xiaomi TV Stick 4K, vc50317) the library load throws
            // UnsatisfiedLinkError which extends Error. App stays degraded.
            try {
                Libbox.setLocale(Locale.getDefault().toLanguageTag())
            } catch (e: Throwable) {
                Log.e("Application", "Libbox.setLocale failed (libgojni load?): ${e.javaClass.simpleName}: ${e.message}", e)
                try { Libbox.setLocale("en") } catch (_: Throwable) {}
            }
            val baseDir = filesDir.apply { mkdirs() }
            // External storage path is unreliable on multi-user Android TVs:
            // app installed under user 0 but process runs as user 10+, so
            // /storage/emulated/0/Android/data/<pkg>/... returns EACCES.
            // BRAVIA VH2 was the first known case; later we saw Haier
            // MatrixTV, Skyworth, Xiaomi MiBox S all hit it (vc50317-50318
            // CreateService cache.db permission denied cluster). Test write
            // access at startup; on failure fall back to internal filesDir.
            // Self-healing flag: BoxService sets it when sing-box CreateService
            // throws cache-file permission denied. On next launch we skip
            // external entirely. Spares us mass-migrating healthy users while
            // still recovering devices whose write_test passed but cache.db
            // open later EACCES'd (Haier multi-user firmware quirk).
            //
            // The same flag is set when external storage does not answer at
            // all: it is asked off this thread, on a Context of its own, with
            // a time limit (bg/CoreStorage) — getExternalFilesDir called here
            // stayed in the storage for 40 s and more on two devices and held
            // this Context's lock, behind which the home screen and the VPN's
            // start waited.
            val storagePrefs = getSharedPreferences("storage", Context.MODE_PRIVATE)
            val forceInternal = storagePrefs.getBoolean("use_internal", false)
            val workingDir = if (Build.DEVICE == "BRAVIA_VH2" || forceInternal) {
                if (forceInternal) Log.i("Application", "Using internal storage (use_internal flag)")
                baseDir
            } else {
                com.vpn4tv.app.bg.CoreStorage.choose(
                    internal = baseDir,
                    onLate = { storagePrefs.edit().putBoolean("use_internal", true).commit() },
                ) { com.vpn4tv.app.bg.CoreStorage.externalIfWritable(this@Application) }
            }
            val tempDir = cacheDir.apply { mkdirs() }
            workingDir.mkdirs()
            consumeCrashLog(tempDir)
            setupLibbox(baseDir, workingDir, tempDir)
            UpdateProfileWork.reconfigureUpdater()
          } finally {
            com.vpn4tv.app.utils.CoreLoadMark.done(this@Application)
            // Open BoxService's start gate once the Libbox first-touch + setup
            // are done (or degraded). A degraded Libbox makes CommandServer.start
            // throw — handled there — which beats hanging auto-connect for 60s.
            markLibboxReady()
          }
          // Only a core that is really there has loaded again: with no library for the device setupLibbox returns too.
          if (runCatching { Libbox.version() }.isSuccess) {
              com.vpn4tv.app.utils.CoreLoadMark.reportEarlierGiveUps(this@Application)
          }
        }

        // "Russia direct" rule sets: assets → internal files dir, checked against
        // their constants. Its own coroutine, outside the Libbox start gate
        // above: it never touches Libbox, and a slow flash must not hold the
        // service's start. BoxService copies them itself if this has not run
        // yet or failed; a failure only logs.
        @Suppress("OPT_IN_USAGE")
        GlobalScope.launch(Dispatchers.IO) {
            try {
                com.vpn4tv.app.bg.RuleSetFiles.ensure(this@Application)
            } catch (t: Throwable) {
                Log.w("Application", "rule sets not copied: ${t.message}")
            }
        }

        // Phones: the Quick Settings tile, the widget and the Connect shortcut
        // follow the VPN (their work runs off the main thread).
        try {
            com.vpn4tv.app.bg.QuickControls.init(this)
        } catch (e: Throwable) {
            Log.e("Application", "QuickControls.init failed: ${e.message}", e)
        }
    }

    fun reloadSetupOptions() {
        // No-op for libbox 1.13.x; setup options are set once at startup
    }

    /**
     * Diagnostic one-shot: if a previous process aborted inside the Go runtime,
     * debug.SetCrashOutput wrote a goroutine dump to go_crash.log (confirmed
     * the only writer — stderr is redirected to a separate CrashReport file).
     * Read it, log it with the bridge subset that was active, and move it aside
     * so the next launch boots clean.
     *
     * LOG-ONLY — we no longer rethrow it as an uncaught exception. The rethrow
     * (a) crashed the app on the launch AFTER any Go crash (the throw lived in
     * a GlobalScope coroutine with no handler → process death), inflicting a
     * second failure on the user; (b) doubled the crash-rate metric; and Play
     * stripped the synthetic stack frames anyway, so it yielded no readable
     * data. The full dump goes to logcat now; a server upload to bell.a4e.ar
     * (planned) will give untruncated off-device dumps + bridge correlation.
     */
    private fun consumeCrashLog(tempDir: File) {
        val crashFile = File(tempDir, "go_crash.log")
        // go_crash.log is the SetCrashOutput (crashFD) file: it holds the
        // post-throw traceback but NOT the pre-throw runtime diagnostics. The
        // ".stderr" companion captures fd 2 (writeErrData write(2,...)), which
        // receives the full stream INCLUDING the reportZombies/badPointer
        // preamble that carries the span size class. Gate on go_crash.log
        // (the reliable "a crash happened" signal), then prefer .stderr content.
        if (!crashFile.exists() || crashFile.length() == 0L) return
        val stderrFile = File(tempDir, "go_crash.log.stderr")
        // Before anything moves or deletes it: the exit report must not send this crash again (ExitReasons).
        com.vpn4tv.app.utils.ExitReasons.markGoDump(this, maxOf(crashFile.lastModified(), stderrFile.lastModified()))
        // One-shot, moved aside BEFORE the read: a dump that cannot be read
        // must not be read again at the next launch. A .stderr of about 64 MB,
        // read whole, ran a TV out of memory here at every launch, before
        // Libbox.setup could empty it (5.4.2, crash group 299f0bdf6e).
        val consumedCrash = File(tempDir, "go_crash_consumed.log")
        val consumedStderr = File(tempDir, "go_crash_consumed.log.stderr")
        runCatching { crashFile.renameTo(consumedCrash) }
        runCatching { stderrFile.renameTo(consumedStderr) }
        val source = listOf(consumedStderr, stderrFile, consumedCrash, crashFile)
            .firstOrNull { it.length() > 0L } ?: return
        val content = try {
            com.vpn4tv.app.utils.CrashDumpFile.read(source)
        } catch (t: Throwable) {
            Log.e("Application", "consumeCrashLog read failed: ${t.javaClass.simpleName}: ${t.message}")
            return
        } finally {
            // A dump larger than what is read and sent is not kept on the device.
            val kept = com.vpn4tv.app.utils.CrashDumpFile.HEAD.toLong() + com.vpn4tv.app.utils.CrashDumpFile.TAIL
            listOf(consumedStderr, consumedCrash).forEach { if (it.length() > kept) it.delete() }
        }

        val bridges = sessionBridges()
        Log.e("Application", "Previous Go crash dump (${content.length} bytes, $bridges):\n$content")
        // Upload the full untruncated dump off-device — Play strips/truncates
        // the synthetic frames so the native tombstones are dead ends; the
        // SetCrashOutput dump (all goroutines + the real throw) is the only way
        // to root-cause the residual heap corruption. Best-effort, off-thread.
        com.vpn4tv.app.utils.CrashUpload.upload(content, bridges, "crash")
    }

    /**
     * Bridge subset that was active when sing-box last ran (BoxService writes
     * it), plus whether the FakeDNS health check had auto-disabled: the
     * X-Bridges context of a Go crash dump and of an exit report.
     */
    internal fun sessionBridges(): String {
        val sessionPrefs = getSharedPreferences("session", Context.MODE_PRIVATE)
        return buildString {
            append("xray=").append(if (sessionPrefs.getBoolean("xray", false)) "Y" else "N")
            append(" outline=").append(if (sessionPrefs.getBoolean("outline", false)) "Y" else "N")
            append(" wireproxy=").append(if (sessionPrefs.getBoolean("wireproxy", false)) "Y" else "N")
            append(" fakeDnsAutoDisabled=").append(sessionPrefs.getBoolean("fakeDns_auto_disabled", false))
        }
    }

    private fun setupLibbox(baseDir: File, workingDir: File, tempDir: File) {
        // Play Vitals strips Throwable.getMessage() from error reports but
        // preserves stack frames verbatim. Inject the Go error text as a
        // synthetic StackTraceElement so it shows up at the top of the
        // report — "at <message>(Err.go)" — the only way to get diagnostic
        // detail past Vitals' PII filter (vc50312/50313 proxyerror cluster
        // otherwise arrives bare, no message, no cause).
        try {
            Libbox.setup(createSetupOptions(baseDir, workingDir, tempDir))
        } catch (t: Throwable) {
            // Native lib never loaded (Play split ABI misdelivery → go.Seq
            // class erroneous → NoClassDefFoundError/UnsatisfiedLinkError on
            // every libbox touch). Permanent for the install — DON'T crash.
            // Mark broken so HomeScreen shows a reinstall-from-bell.a4e.ar
            // banner (the direct universal APK carries both ABIs), and degrade.
            if (NativeLib.isLoadFailure(t)) {
                Log.e("Application", "Libbox native lib unavailable — install broken, degrading", t)
                NativeLib.markBroken(this)
                return
            }
            val rawMsg = t.message ?: t.javaClass.simpleName
            Log.e("Application", "Libbox.setup failed: $rawMsg", t)
            val safe = rawMsg.take(180).replace(Regex("[^A-Za-z0-9 ._:/=+-]"), "_")
            val wrapped = RuntimeException("Libbox.setup: $safe", t)
            wrapped.stackTrace = arrayOf(
                StackTraceElement("LibboxSetupMsg", safe, "Err.go", 1),
            ) + wrapped.stackTrace
            throw wrapped
        }
    }

    /**
     * Migrate subscription URLs from any Flutter-era hiddify install to the
     * native Room DB, then wipe every legacy state blob that lingers on disk.
     *
     * Why the broad sweep: users reported 2.3 → 5.0 upgrades booting into a
     * broken state where the app launched but nothing worked until they
     * cleared cache / reinstalled. The old code only touched
     * `app_flutter/db.sqlite` with the `profile_entries` table — that schema
     * is from late 4.x. Older Flutter builds shipped different layouts, and
     * other Flutter state (FlutterSharedPreferences, stale sing-box caches
     * under files/, abandoned databases/ entries) was never removed, so the
     * native code inherited conflicting state.
     *
     * On first v5 run we look for *any* legacy marker and, if present:
     *   1. harvest subscription URLs from every known legacy schema we can
     *      probe — tolerating missing tables / columns;
     *   2. wipe cacheDir, `app_flutter/`, Flutter shared_prefs, any legacy
     *      Room DBs under databases/, and stray files in filesDir.
     * This runs once, guarded by the `v5_migrated` flag.
     */
    private fun migrateLegacyProfiles() {
        val prefs = getSharedPreferences("migration", Context.MODE_PRIVATE)
        if (prefs.getBoolean("v5_migrated", false)) return
        try {
            val dataRoot = filesDir.parentFile ?: return

            // Any of these signals the user had a Flutter-era hiddify install
            // in this package, even if the DB itself is unreadable.
            val legacySignals = listOf(
                File(dataRoot, "app_flutter"),
                File(dataRoot, "shared_prefs/FlutterSharedPreferences.xml"),
            )
            val isUpgrade = legacySignals.any { it.exists() }

            // hiddify's drift DB has lived at a few names over its history.
            // From app_database era → db_v1 era it was always `db.sqlite`;
            // during the db_v2 coexistence era there was also a `db_v2.sqlite`
            // next to it; after commit fd59c8db (Oct 2025) v2 was renamed
            // back to `db.sqlite`. Every schema version (v1–v5) uses the
            // same `profile_entries` table with `name` and `url` columns —
            // `url` is NOT NULL in v1 and nullable in v2+, so the same query
            // works everywhere.
            val candidateDbPaths = listOf(
                "app_flutter/db.sqlite",
                "app_flutter/db_v2.sqlite",
            )
            val candidateTables = listOf("profile_entries")
            val harvested = linkedMapOf<String, String>() // url -> name (dedup by url)
            for (rel in candidateDbPaths) {
                val f = File(dataRoot, rel)
                if (!f.exists()) continue
                try {
                    val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                        f.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                    )
                    for (table in candidateTables) {
                        try {
                            db.rawQuery(
                                "SELECT name, url FROM $table WHERE url IS NOT NULL AND url != ''",
                                null,
                            ).use { c ->
                                while (c.moveToNext()) {
                                    val name = c.getString(0) ?: "Key"
                                    val url = c.getString(1) ?: continue
                                    if (url.startsWith("http") && url !in harvested) harvested[url] = name
                                }
                            }
                        } catch (_: Exception) { /* table absent or shape differs */ }
                    }
                    db.close()
                } catch (e: Exception) {
                    Log.w("Migration", "unreadable legacy db ${f.path}: ${e.message}")
                }
            }

            if (isUpgrade) {
                Log.i("Migration", "legacy install detected, harvested ${harvested.size} URLs, wiping state")
                runCatching { File(dataRoot, "app_flutter").deleteRecursively() }
                // Do NOT delete the `databases/` directory itself — only its
                // files. One user on 50016 hit SQLiteCantOpenDatabaseException
                // from Application.onCreate because `deleteRecursively()` had
                // removed the parent dir and the subsequent Room open
                // couldn't recreate it on their device (likely a vendor FS
                // quirk — the usual mkdirs() path inside SQLiteOpenHelper is
                // a noop if the parent is already present and can fail
                // silently when it isn't). Delete only Flutter-era files by
                // name; 5.x's own profiles.db/settings.db do not exist yet
                // on the first boot after upgrade so nothing worth keeping is
                // lost, but the directory stays.
                val dbDir = File(dataRoot, "databases")
                runCatching {
                    dbDir.listFiles()?.forEach { it.delete() }
                }
                // Defence in depth: if something else deleted the dir out from
                // under us, recreate it so Settings.ensureXrayPortBase below
                // doesn't land on a missing parent.
                runCatching { dbDir.mkdirs() }

                runCatching { cacheDir.deleteRecursively(); cacheDir.mkdirs() }
                runCatching {
                    File(dataRoot, "shared_prefs").listFiles()?.forEach { f ->
                        if (f.name.startsWith("FlutterSharedPreferences") ||
                            f.name.contains("hiddify", ignoreCase = true)
                        ) f.delete()
                    }
                }
                // No native-app state exists yet on the first v5 boot, so it's
                // safe to nuke anything that happens to be in filesDir — those
                // are leftovers from Flutter sing-box-core directories.
                runCatching {
                    filesDir.listFiles()?.forEach { it.deleteRecursively() }
                }
            }

            val editor = prefs.edit().putBoolean("v5_migrated", true)
            if (harvested.isNotEmpty()) {
                editor.putString("v5_migrate_urls", harvested.keys.joinToString("\n"))
                editor.putString("v5_migrate_names", harvested.values.joinToString("\n"))
            }
            editor.apply()
        } catch (e: Exception) {
            Log.w("Migration", "migration failed: ${e.message}")
            prefs.edit().putBoolean("v5_migrated", true).apply()
        }
    }

    private fun createSetupOptions(baseDir: File, workingDir: File, tempDir: File): SetupOptions = SetupOptions().also {
        it.basePath = baseDir.path
        it.workingPath = workingDir.path
        it.tempPath = tempDir.path
        it.fixAndroidStack = Bugs.fixAndroidStack
        it.logMaxLines = 3000
        it.debug = BuildConfig.DEBUG
        // Diagnostic: Go runtime writes goroutine dump here on abort
        // (debug.SetCrashOutput). Kotlin logs it on next launch — see
        // consumeCrashLog().
        it.crashLogPath = File(tempDir, "go_crash.log").path
    }

    companion object {
        init {
            // SIGSYS seccomp workaround must be installed BEFORE libbox.so
            // loads. On Android < 12 seccomp blocks certain syscalls (arm32
            // syscall 422 = futex_time64, 434 = pidfd_open, etc.) that
            // Go 1.23+ runtime uses; the handler writes -ENOSYS into the
            // return register so Go's wrapper falls back. See golang/go#70508.
            try {
                System.loadLibrary("sigsys_handler")
            } catch (e: UnsatisfiedLinkError) {
                Log.e("Application", "failed to load sigsys_handler", e)
            }
        }

        lateinit var application: BoxApplication
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val packageManager by lazy { application.packageManager }
        val powerManager by lazy { application.getSystemService<PowerManager>()!! }
        val notificationManager by lazy { application.getSystemService<NotificationManager>()!! }
        /** Null on a device without Wi-Fi (TV boxes with Ethernet only: Wi-Fi is optional in the manifest). */
        val wifiManager: WifiManager? by lazy { application.getSystemService<WifiManager>() }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }

        /**
         * Released once onCreate has finished the Libbox first-touch
         * (setLocale → boots the 70 MB .so + Go runtime) and Libbox.setup().
         * BoxService awaits this before its own first Libbox call
         * (CommandServer.start): at boot the onCreate setup coroutine and
         * BootReceiver's auto-connect coroutine both first-touch Libbox
         * concurrently, which deadlocks the gomobile/Go runtime boot on a
         * minority of TVs — the "reinstall fixes / reboot brings it back"
         * connect hang introduced in 50329 when both paths moved off the main
         * thread. Serializing first-touch through onCreate removes the race.
         */
        private val libboxReady = java.util.concurrent.CountDownLatch(1)
        fun markLibboxReady() = libboxReady.countDown()
        fun awaitLibboxReady(timeoutMs: Long): Boolean =
            libboxReady.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
}
