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
 * (`Thread { }` bodies) are covered by neither — tracked in docs/AUDIT_MINIMAL_CODE.md.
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

private const val CRASH_TAG = "AAD_CrashGuard"
