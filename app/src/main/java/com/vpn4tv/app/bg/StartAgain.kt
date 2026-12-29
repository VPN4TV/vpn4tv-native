package com.vpn4tv.app.bg

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * A start of the VPN that took too long: how long that is, and one more try made by the app itself.
 *
 * Most such starts begin right after the TV was switched on, when it is busy with everything at once: of 88 starts
 * the watchdog ended in 5.8.3 (December 2026) 65 had begun within five minutes of switching on, and one device in
 * 78 hung again on the next try. Nobody made that try, though: the process was gone, the VPN off until somebody
 * opened the app. Now the start gets more time there, and after an end [RestartService], which Android creates again
 * with the process gone, connects once more. Once only: a start that hangs again needs a person.
 */
internal object StartAgain {
    private const val TAG = "StartAgain"
    private const val PREFS = "start_again"
    private const val KEY_BOOT = "boot"
    private const val KEY_AT = "at"
    private const val KEY_DUE = "due"

    /** What a start may take on a device that has been on for a while. */
    const val LIMIT_MS = 45_000L

    /** And on one that was switched on less than [JUST_ON_MS] ago. */
    const val LIMIT_JUST_ON_MS = 120_000L
    const val JUST_ON_MS = 5 * 60_000L

    /** One try of the app's own within this time. */
    const val INTERVAL_MS = 10 * 60_000L

    /** Android creates the service again within seconds; much later it is not about that start any more. */
    const val DUE_MS = 2 * 60_000L

    /** This process has asked for one more try and is about to end: nothing may stop [RestartService] now. */
    @Volatile
    var asked = false
        private set

    fun limitMs(sinceBoot: Long): Long = if (sinceBoot < JUST_ON_MS) LIMIT_JUST_ON_MS else LIMIT_MS

    /** Whether one more try may be made at [now]: none was made within [INTERVAL_MS]; both by the clock since this boot. */
    fun allowed(sameBoot: Boolean, last: Long, now: Long): Boolean = !sameBoot || last > now || now - last >= INTERVAL_MS

    fun stillDue(due: Boolean, sameBoot: Boolean, at: Long, now: Long): Boolean = due && sameBoot && now - at in 0 until DUE_MS

    /**
     * The process is about to end itself because of a start: asks for one more try after it. False when the app has
     * made one already or Android would not take the request; then the user is told to connect again.
     */
    fun ask(context: Context): Boolean = try {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boot = bootCount(context)
        val now = SystemClock.elapsedRealtime()
        if (!allowed(prefs.getInt(KEY_BOOT, -1) == boot, prefs.getLong(KEY_AT, 0), now)) {
            Log.w(TAG, "a try of the app's own has just been made, no other")
            false
        } else {
            // Written now, not later: this process ends in a moment.
            asked = prefs.edit().putInt(KEY_BOOT, boot).putLong(KEY_AT, now).putBoolean(KEY_DUE, true).commit() &&
                RestartService.askOnce(context)
            asked
        }
    } catch (t: Throwable) {
        Log.w(TAG, "one more try not asked for: ${t.message}")
        false
    }

    /** In the new process: whether the VPN is to be started because of [ask]. Answers so once. */
    fun take(context: Context): Boolean = try {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val due = stillDue(
            prefs.getBoolean(KEY_DUE, false), prefs.getInt(KEY_BOOT, -1) == bootCount(context),
            prefs.getLong(KEY_AT, 0), SystemClock.elapsedRealtime(),
        )
        prefs.edit().remove(KEY_DUE).apply()
        due
    } catch (t: Throwable) {
        Log.w(TAG, "whether to try again is not known: ${t.message}")
        false
    }

    /** Which boot this is; Android 6 does not count them, and there a clock that started anew tells ([allowed]). */
    private fun bootCount(context: Context): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } else {
            0
        }
}
