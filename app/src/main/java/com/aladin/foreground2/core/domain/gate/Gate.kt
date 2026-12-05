package com.aladin.foreground2.core.domain.gate

import com.aladin.foreground2.core.domain.watch.WatchMode

/** Where one watched app's gate is. Times are epoch ms. */
sealed interface GateState {
    /**
     * Nothing pending: the next entry starts a breath. In front, this only lasts while a lock screen whose lock just
     * ended is still up (Go home is the way out); otherwise the coordinator's reconcile starts a breath.
     */
    data object Idle : GateState

    /** Breath overlay is showing; started at [startedAt]. */
    data class Breathing(
        val startedAt: Long,
    ) : GateState

    /** "Block this app?" prompt is showing. */
    data object Prompting : GateState

    /**
     * Lock duration picker is showing. [fromBreath]: opened by "Lock it now" mid-breath, with [breathRemainingMs] of
     * the breath still owed; cancelling resumes the breath with exactly that much left (its countdown is paused while
     * the picker is open). Opened from the prompt's Yes, it has no cancel.
     */
    data class PickingDuration(
        val fromBreath: Boolean = false,
        val breathRemainingMs: Long = 0L,
    ) : GateState

    /**
     * App is usable without an overlay until [until] (wall clock), fixed when the window started from the app's mode
     * then; a later mode change only affects the next window. The window keeps running while the app is not in front:
     * coming back before [until] needs no breath. In memory only.
     */
    data class Allowed(
        val until: Long,
    ) : GateState

    /**
     * App is locked until [until]. Once `now >= until` the lock has expired: the next event moves to [Idle] (or
     * straight into a breath, for an entry) with [GateEffect.DeleteLock].
     */
    data class Locked(
        val until: Long,
    ) : GateState
}

/**
 * Inputs to the gate. The service sends [Entered]/[Left] when the app becomes / stops being the front app, and
 * [Tick] on each poll while the app is in front, and to any app whose lock has ended. The overlay sends
 * [BreathFinished], [LockNowRequested], the answers and the picker's Start / cancel. [LockAdded] comes from the
 * locks table.
 */
sealed interface GateEvent {
    data class Entered(
        val now: Long,
    ) : GateEvent

    data class Left(
        val now: Long,
    ) : GateEvent

    data class BreathFinished(
        val now: Long,
    ) : GateEvent

    /** No on the prompt: the window that starts lasts as long as [mode]'s, read at this moment. */
    data class AnsweredNo(
        val now: Long,
        val mode: WatchMode,
    ) : GateEvent

    data object AnsweredYes : GateEvent

    /** "Lock it now" tapped on the breath screen. */
    data class LockNowRequested(
        val now: Long,
    ) : GateEvent

    /** Back tapped on a picker opened by [LockNowRequested]. */
    data class PickerCancelled(
        val now: Long,
    ) : GateEvent

    data class LockStarted(
        val until: Long,
    ) : GateEvent

    /** A lock until [until] was stored outside the overlay (from the app's Home screen). */
    data class LockAdded(
        val until: Long,
    ) : GateEvent

    data class Tick(
        val now: Long,
    ) : GateEvent
}

/** Side effects the caller (service) must carry out after a transition, in order. */
sealed interface GateEffect {
    data object ShowBreath : GateEffect

    data object ShowPrompt : GateEffect

    data object ShowDurationPicker : GateEffect

    data class ShowLockScreen(
        val until: Long,
    ) : GateEffect

    data object HideOverlay : GateEffect

    /** Show the usage pill counting down to [until] (rule 10): the app is in front in its allowed window. */
    data class ShowPill(
        val until: Long,
    ) : GateEffect

    /** Hide the usage pill: the app left the front, or its window is over. */
    data object HidePill : GateEffect

    data class PersistLock(
        val until: Long,
    ) : GateEffect

    /** The lock has ended: delete its stored row. */
    data object DeleteLock : GateEffect
}

/** Result of [GateMachine.reduce]. Same state and no effects means the event was ignored. */
data class Transition(
    val state: GateState,
    val effects: List<GateEffect> = emptyList(),
)
