package io.github.nitsuya.aa.display.xposed.util

import android.os.Handler
import android.os.Looper
import android.os.Message
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * system_server crash isolation.
 *
 * Why this exists: `Looper.loop()` only **rethrows** what a posted task throws, and
 * `RuntimeInit.commonInit` installs `KillApplicationHandler` as the process-wide default
 * uncaught exception handler for every zygote-forked process — `system_server` included —
 * whose `finally` runs `killProcess(myPid())`. One stray unchecked exception out of anything
 * we post / launch therefore takes the whole framework down (soft reboot), and since this
 * module is injected at boot, a deterministic throw repeats every boot.
 *
 * Two entry points cover our whole system_server-side surface without call-site churn:
 *  - [SafeHandler] — every task posted to the system_server main looper or to one of our own
 *    HandlerThreads. `dispatchMessage` is the single funnel, so Runnables, token messages and
 *    `handleMessage` are all isolated.
 *  - [crashGuard] — the [CoroutineExceptionHandler] to put into every scope / launch used on
 *    the system_server side (`GlobalScope` shortcuts, split controller scope, policy scopes).
 *
 * Hook callbacks are already isolated by [hookBefore] / [hookAfter]. Raw worker threads
 * (`Thread { }` bodies) are covered by neither: guard them with [guardWorkerThread] where
 * the body does not already catch its own faults (docs/AUDIT_MINIMAL_CODE.md §K-C).
 */
class SafeHandler(looper: Looper) : Handler(looper) {
    override fun dispatchMessage(msg: Message) {
        try {
            super.dispatchMessage(msg)
        } catch (t: Throwable) {
            log(CRASH_TAG, "posted task failed on ${looper.thread.name}", t)
        }
    }
}

/** Log-and-swallow handler for system_server-side coroutines (see [SafeHandler]). */
val crashGuard = CoroutineExceptionHandler { _, t ->
    log(CRASH_TAG, "uncaught in module coroutine (swallowed to spare system_server)", t)
}

/**
 * Crash guard for a **raw module worker thread**, which [SafeHandler] (posted tasks) and
 * [crashGuard] (coroutines) both miss: the process-wide default UEH from
 * `RuntimeInit.commonInit` still runs `killProcess(myPid())` in `system_server`.
 *
 * Call before [Thread.start]. It does **not** change what the body does — long-running loops
 * keep their own per-iteration handling — it only keeps a stray throw from reaching that
 * default handler. A thread that dies here is normally rebuilt by the module's own watchdog /
 * rearm path, which is the whole point: a degraded capture beats a soft reboot.
 */
fun guardWorkerThread(thread: Thread, what: String): Thread = thread.apply {
    uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { t, e ->
        log(CRASH_TAG, "uncaught in ${t.name} [$what] — swallowed to spare system_server", e)
    }
}

private const val CRASH_TAG = "AAD_CrashGuard"
