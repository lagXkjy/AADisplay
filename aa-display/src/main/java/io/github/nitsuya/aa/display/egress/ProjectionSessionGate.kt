package io.github.nitsuya.aa.display.egress

import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-process flag for whether a **secondary egress** session is live
 * (wireless CarPlay Source **or** native AAP).
 *
 * Owners are tracked by key ([OWNER_CARPLAY] / [OWNER_AAP]) so a late
 * teardown `false` from the channel being switched away cannot clobber the
 * channel that already went live. Aggregate live = any owner present.
 *
 * Binder / method names still say "CarPlay" for AIDL stability
 * ([io.github.nitsuya.aa.display.xposed.ICoreManager.reportCarPlaySessionLive]);
 * system_server maps that to [io.github.nitsuya.aa.display.ui.window.DisplaySessionPolicy.onSecondaryEgressLiveChanged].
 *
 * Video is exclusive: the shared GL / split VDs in
 * [io.github.nitsuya.aa.display.media.host.HostDisplaySession] belong to whichever owner
 * armed them. A channel must neither destroy **nor stop** the shared session while another
 * owner is live ([isOwnedByOther] true for its own key); for "is my Host up" it must ask
 * [io.github.nitsuya.aa.display.media.host.HostDisplaySession.isOwnedBy], never the bare
 * aggregate liveness of the shared session.
 */
object ProjectionSessionGate {
    const val OWNER_CARPLAY = "cp"
    const val OWNER_AAP = "aap"

    private val lock = Any()
    private val owners = linkedSetOf<String>()
    private val secondaryEgressLive = AtomicBoolean(false)

    /**
     * Acquire or release [owner]'s claim on the secondary-egress live bit.
     * @return aggregate live after the update (report this to system_server).
     */
    fun setOwnerLive(owner: String, live: Boolean): Boolean {
        synchronized(lock) {
            if (live) owners.add(owner) else owners.remove(owner)
            val now = owners.isNotEmpty()
            secondaryEgressLive.set(now)
            return now
        }
    }

    /** True when any secondary egress owner is live. */
    fun isCarPlayLive(): Boolean = secondaryEgressLive.get()

    /** True when some owner other than [self] currently holds the live bit. */
    fun isOwnedByOther(self: String): Boolean {
        synchronized(lock) {
            return owners.any { it != self }
        }
    }
}
