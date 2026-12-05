package com.aladin.foreground2.service.detection

import com.aladin.foreground2.core.config.Timing
import com.aladin.foreground2.core.data.repo.LockRepository
import com.aladin.foreground2.core.domain.Clock
import com.aladin.foreground2.core.domain.gate.GateEffect
import com.aladin.foreground2.core.domain.gate.GateEvent
import com.aladin.foreground2.core.domain.gate.GateMachine
import com.aladin.foreground2.core.domain.gate.GateState
import com.aladin.foreground2.core.domain.watch.WatchMode
import com.aladin.foreground2.core.domain.watch.WatchedApp
import com.aladin.foreground2.core.logging.Log
import javax.inject.Inject
import javax.inject.Singleton

/** Everything that drives the gates, fed to [GateCoordinator.handle] one at a time. */
sealed interface GateInput {
    /** The watched-apps table changed: an app was added or removed, or its mode changed. */
    data class WatchedChanged(
        val apps: List<WatchedApp>,
    ) : GateInput

    data class FrontChanged(
        val change: FrontAppChanged,
    ) : GateInput

    /** One poll interval passed while the screen is on. */
    data class Tick(
        val at: Long,
    ) : GateInput

    /** The breath overlay for [packageName] finished its countdown at [at]. */
    data class BreathFinished(
        val packageName: String,
        val at: Long,
    ) : GateInput

    /** The user tapped No on [packageName]'s prompt at [at]. */
    data class AnsweredNo(
        val packageName: String,
        val at: Long,
    ) : GateInput

    /** The user tapped Yes on [packageName]'s prompt. */
    data class AnsweredYes(
        val packageName: String,
    ) : GateInput

    /** The user tapped "Lock it now" on [packageName]'s breath at [at]. */
    data class LockNowRequested(
        val packageName: String,
        val at: Long,
    ) : GateInput

    /** The user tapped Back on [packageName]'s picker opened from the breath, at [at]. */
    data class PickerCancelled(
        val packageName: String,
        val at: Long,
    ) : GateInput

    /** The user tapped Start on [packageName]'s duration picker, locking it until [until]. */
    data class LockStarted(
        val packageName: String,
        val until: Long,
    ) : GateInput

    /** The locks table changed: package name -> unlock time for every stored lock (Home can add one). */
    data class LocksChanged(
        val locks: Map<String, Long>,
    ) : GateInput
}

/**
 * One gate moved: [packageName] (shown to the user as [label]) went [from] -> [to], and the caller must carry out
 * [effects].
 */
data class GateUpdate(
    val packageName: String,
    val from: GateState,
    val to: GateState,
    val effects: List<GateEffect>,
    val label: String,
)

/**
 * Holds every watched app's gate state in memory and turns front-app changes into Entered/Left, poll ticks into
 * Tick for the watched app in front (and for any app whose lock has ended), and overlay events into the matching gate
 * events. Each tick also reconciles the app in front: a watched app that is in front, Idle and without an overlay
 * (an entry that was missed) gets its breath. An allowed window outlives leaving the app (rule 5). Locks are the
 * exception to "in memory": [loadLocks] reads the active ones from [LockRepository] when the service starts,
 * PersistLock / DeleteLock effects are written back before [handle] returns, and
 * [GateInput.LocksChanged] (the locks table as a Flow) picks up locks stored elsewhere, i.e. from Home. Each app's
 * mode comes with [GateInput.WatchedChanged] and is read when No starts a window, so a mode change never alters a
 * running window, only the next one.
 * Not thread-safe: call [loadLocks] and [handle] from one coroutine.
 */
@Singleton
class GateCoordinator
    @Inject
    constructor(
        private val timing: Timing,
        private val clock: Clock,
        private val locks: LockRepository,
    ) {
        private var watched: Map<String, WatchedApp> = emptyMap()
        private val states = mutableMapOf<String, GateState>()
        private var front: String? = null

        /** Apps whose breath, prompt, picker or lock screen is up, as of the effects handed out so far. */
        private val overlayUp = mutableSetOf<String>()

        /** Unlock time per package, mirroring the repository. Survives an app being unwatched and rewatched. */
        private val lockedUntil = mutableMapOf<String, Long>()

        /** An app with no gate state yet (just loaded, or rewatched) starts Locked if it has a lock, else Idle. */
        fun stateOf(packageName: String): GateState =
            states[packageName] ?: lockedUntil[packageName]?.let(GateState::Locked) ?: GateState.Idle

        /**
         * Starts from scratch for a (re)started service: forgets every in-memory gate (allowed windows are lost by
         * design, rule 9; any overlay was removed when the service stopped), then loads the active locks from the
         * repository so they keep being enforced, deleting any that ended while it wasn't running. Call before
         * [handle], then send the watched list.
         */
        suspend fun loadLocks() {
            if (states.isNotEmpty()) Log.i(Log.Area.Gate) { "reset, dropping in-memory gates $states" }
            states.clear()
            overlayUp.clear()
            lockedUntil.clear()
            watched = emptyMap()
            front = null
            locks.deleteEnded()
            val active = locks.activeLocks()
            lockedUntil.putAll(active)
            Log.i(Log.Area.Gate) { "loaded ${active.size} active lock(s): $active" }
        }

        suspend fun handle(input: GateInput): List<GateUpdate> =
            when (input) {
                is GateInput.WatchedChanged -> onWatchedChanged(input.apps)
                is GateInput.FrontChanged -> onFrontChanged(input.change)
                is GateInput.Tick -> onTick(input.at)
                is GateInput.BreathFinished -> sendIfWatched(input.packageName, GateEvent.BreathFinished(input.at))
                is GateInput.AnsweredNo ->
                    sendIfWatched(input.packageName, GateEvent.AnsweredNo(input.at, watched.modeOf(input.packageName)))
                is GateInput.AnsweredYes -> sendIfWatched(input.packageName, GateEvent.AnsweredYes)
                is GateInput.LockNowRequested -> sendIfWatched(input.packageName, GateEvent.LockNowRequested(input.at))
                is GateInput.PickerCancelled -> sendIfWatched(input.packageName, GateEvent.PickerCancelled(input.at))
                is GateInput.LockStarted -> sendIfWatched(input.packageName, GateEvent.LockStarted(input.until))
                is GateInput.LocksChanged -> onLocksChanged(input.locks)
            }

        /**
         * Picks up locks that are new or later than the ones known here. That is a lock started from Home; the
         * coordinator's own PersistLock echoes back unchanged and is ignored, as are deleted rows (ended locks are
         * handled on [onTick]) and rows that ended but aren't deleted yet. An unwatched app's lock is only remembered,
         * for when it is rewatched.
         */
        private suspend fun onLocksChanged(stored: Map<String, Long>): List<GateUpdate> {
            val now = clock.nowMillis()
            val added = stored.filter { (pkg, until) -> until > now && until > (lockedUntil[pkg] ?: Long.MIN_VALUE) }
            return added.mapNotNull { (pkg, until) ->
                Log.i(Log.Area.Gate) {
                    "lock received from repository pkg=$pkg until=$until (was ${lockedUntil[pkg]})" +
                        if (pkg in watched) "" else ", not watched"
                }
                lockedUntil[pkg] = until
                if (pkg in watched) send(pkg, GateEvent.LockAdded(until)) else null
            }
        }

        /** Overlay events can arrive after the app was unwatched; those are dropped. */
        private suspend fun sendIfWatched(
            packageName: String,
            event: GateEvent,
        ): List<GateUpdate> = listOfNotNull(packageName.takeIf { it in watched }?.let { send(it, event) })

        private suspend fun onFrontChanged(change: FrontAppChanged): List<GateUpdate> {
            val previous = front
            front = change.packageName
            return listOfNotNull(
                previous?.takeIf { it in watched }?.let { send(it, GateEvent.Left(change.at)) },
                change.packageName.takeIf { it in watched }?.let { send(it, GateEvent.Entered(change.at)) },
            )
        }

        /**
         * Ticks the watched app in front, and every app whose lock has ended so its row is deleted promptly (rule 8)
         * even if it isn't in front. Ended locks of unwatched apps have no gate; they are just deleted. Then
         * reconciles the app in front ([reconcile]).
         */
        private suspend fun onTick(at: Long): List<GateUpdate> {
            val ended = lockedUntil.filterValues { it <= at }.keys
            val endedUnwatched = ended - watched.keys
            if (endedUnwatched.isNotEmpty()) {
                lockedUntil.keys -= endedUnwatched
                locks.deleteEnded()
            }
            val ticked =
                (listOfNotNull(front) + ended)
                    .distinct()
                    .filter { it in watched }
                    .mapNotNull { send(it, GateEvent.Tick(at)) }
            return ticked + listOfNotNull(reconcile(at))
        }

        /**
         * Safety net for a missed entry: a watched app in front that is Idle (not Allowed, not Locked) with nothing
         * of ours on screen gets its breath now, as if it had just been entered. Logged, to see how often events go
         * missing. Idle in front with an overlay up is the lock screen of a lock that just ended, which stays.
         */
        private suspend fun reconcile(at: Long): GateUpdate? {
            val pkg = front?.takeIf { it in watched && it !in overlayUp && stateOf(it) == GateState.Idle }
            return pkg?.let {
                Log.w(Log.Area.Gate) { "reconcile: ${watched.getValue(it).label} in front, Idle, no overlay" }
                send(it, GateEvent.Entered(at))
            }
        }

        /**
         * Unwatching an app mid-gate acts like leaving it (hides any overlay), then forgets it. A mode change leaves
         * the gate alone: a running window keeps its end, and the new mode applies from the next No.
         */
        private suspend fun onWatchedChanged(apps: List<WatchedApp>): List<GateUpdate> {
            val next = apps.associateBy { it.packageName }
            val removed = watched.keys - next.keys
            val updates = removed.mapNotNull { send(it, GateEvent.Left(clock.nowMillis())) }
            removed.forEach { states.remove(it) }
            overlayUp -= removed
            if (watched.keys != next.keys) {
                Log.i(Log.Area.Gate) { "watching ${next.values.map { "${it.label} (${it.mode.key})" }}" }
            }
            next.values
                .filter { it.packageName in watched && watched.getValue(it.packageName).mode != it.mode }
                .forEach {
                    Log.i(Log.Area.Gate) {
                        "${it.label} mode ${watched.getValue(it.packageName).mode.key} -> ${it.mode.key}, " +
                            "from the next window (now ${stateOf(it.packageName).name})"
                    }
                }
            watched = next
            return updates
        }

        private suspend fun send(
            packageName: String,
            event: GateEvent,
        ): GateUpdate? {
            val from = stateOf(packageName)
            var transition = GateMachine.reduce(from, event, timing)
            if (transition.state == from && transition.effects.isEmpty()) return null
            transition.effects.filterIsInstance<GateEffect.PersistLock>().singleOrNull()?.let { persist ->
                val stored = locks.lock(packageName, persist.until)
                lockedUntil[packageName] = stored
                // A lock can't be shortened: if a later one already existed, lock until that instead.
                if (stored !=
                    persist.until
                ) {
                    transition = GateMachine.reduce(from, GateEvent.LockStarted(stored), timing)
                }
            }
            if (GateEffect.DeleteLock in transition.effects) {
                lockedUntil.remove(packageName)
                locks.deleteEnded()
            }
            states[packageName] = transition.state
            transition.effects.forEach { effect ->
                when (effect) {
                    GateEffect.ShowBreath, GateEffect.ShowPrompt, GateEffect.ShowDurationPicker,
                    is GateEffect.ShowLockScreen,
                    -> overlayUp += packageName
                    GateEffect.HideOverlay -> overlayUp -= packageName
                    else -> Unit
                }
            }
            val label = watched[packageName]?.label ?: packageName
            Log.i(Log.Area.Gate) {
                "$label ${from.name} -> ${transition.state.name}, " +
                    "effects=${transition.effects}"
            }
            return GateUpdate(packageName, from, transition.state, transition.effects, label)
        }

        private val GateState.name: String
            get() =
                when (this) {
                    is GateState.Breathing -> "Breathing(startedAt=$startedAt)"
                    is GateState.PickingDuration ->
                        if (fromBreath) {
                            "PickingDuration(fromBreath, breathRemainingMs=$breathRemainingMs)"
                        } else {
                            "PickingDuration"
                        }
                    else -> this::class.simpleName.orEmpty()
                }
    }

/** [packageName]'s mode right now. Only asked for watched apps; the default covers the unwatched case. */
private fun Map<String, WatchedApp>.modeOf(packageName: String): WatchMode =
    this[packageName]?.mode ?: WatchMode.DEFAULT
