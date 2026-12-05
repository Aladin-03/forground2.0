package com.aladin.foreground2.core.domain.gate

import com.aladin.foreground2.core.config.Timing
import com.aladin.foreground2.core.domain.gate.GateEffect.DeleteLock
import com.aladin.foreground2.core.domain.gate.GateEffect.HideOverlay
import com.aladin.foreground2.core.domain.gate.GateEffect.HidePill
import com.aladin.foreground2.core.domain.gate.GateEffect.PersistLock
import com.aladin.foreground2.core.domain.gate.GateEffect.ShowBreath
import com.aladin.foreground2.core.domain.gate.GateEffect.ShowDurationPicker
import com.aladin.foreground2.core.domain.gate.GateEffect.ShowLockScreen
import com.aladin.foreground2.core.domain.gate.GateEffect.ShowPill
import com.aladin.foreground2.core.domain.gate.GateEffect.ShowPrompt
import com.aladin.foreground2.core.domain.gate.GateState.Allowed
import com.aladin.foreground2.core.domain.gate.GateState.Breathing
import com.aladin.foreground2.core.domain.gate.GateState.Idle
import com.aladin.foreground2.core.domain.gate.GateState.Locked
import com.aladin.foreground2.core.domain.gate.GateState.PickingDuration
import com.aladin.foreground2.core.domain.gate.GateState.Prompting

/**
 * The gate state machine for one watched app (docs/SPEC.md "Behaviour rules"). Pure: no clock, no I/O. Events
 * that don't apply to the current state (e.g. a stale BreathFinished after the user left) are ignored.
 */
object GateMachine {
    fun reduce(
        state: GateState,
        event: GateEvent,
        timing: Timing,
    ): Transition =
        when (event) {
            is GateEvent.Entered -> onEntered(state, event.now)
            is GateEvent.Left -> onLeft(state, event.now)
            is GateEvent.BreathFinished -> onBreathFinished(state, event.now, timing)
            is GateEvent.AnsweredNo -> onAnsweredNo(state, event, timing)
            GateEvent.AnsweredYes -> onAnsweredYes(state)
            is GateEvent.LockNowRequested -> onLockNowRequested(state, event.now, timing)
            is GateEvent.PickerCancelled -> onPickerCancelled(state, event.now, timing)
            is GateEvent.LockStarted -> onLockStarted(state, event.until)
            is GateEvent.LockAdded -> onLockAdded(state, event.until)
            is GateEvent.Tick -> onTick(state, event.now)
        }

    /**
     * Rule 2 / 7: every entry is a fresh breath, unless an active lock skips straight to the lock screen or an allowed
     * window is still running (rule 5), which just brings the pill back. Rule 8: an ended lock is deleted and the
     * entry breathes; so does an entry after the window ended.
     */
    private fun onEntered(
        state: GateState,
        now: Long,
    ): Transition =
        when {
            state is Allowed && now < state.until -> Transition(state, listOf(ShowPill(state.until)))
            state !is Locked -> startBreath(now)
            state.isActive(now) -> Transition(state, listOf(ShowLockScreen(state.until)))
            else -> startBreath(now).let { it.copy(effects = listOf(DeleteLock) + it.effects) }
        }

    /**
     * Rule 3: leaving mid-breath, prompt or picker ends the sitting (back to Idle). Rule 5: an allowed window keeps
     * running while away; only the pill goes. An active lock stays. Idle still hides: Idle in front means a lock
     * ended under its lock screen, which stays up until the user leaves.
     */
    private fun onLeft(
        state: GateState,
        now: Long,
    ): Transition =
        when (state) {
            Idle, is Breathing, Prompting, is PickingDuration -> Transition(Idle, listOf(HideOverlay))
            is Allowed -> Transition(state, listOf(HidePill))
            is Locked ->
                if (state.isActive(now)) {
                    Transition(state, listOf(HideOverlay))
                } else {
                    Transition(Idle, listOf(DeleteLock, HideOverlay))
                }
        }

    /** Rule 4: prompt only once the full breath has elapsed. */
    private fun onBreathFinished(
        state: GateState,
        now: Long,
        timing: Timing,
    ): Transition =
        if (state is Breathing && now - state.startedAt >= timing.breathDurationMillis) {
            Transition(Prompting, listOf(ShowPrompt))
        } else {
            Transition(state)
        }

    /** Rule 5: the window lasts as long as the app's mode says, at the moment No was tapped. */
    private fun onAnsweredNo(
        state: GateState,
        event: GateEvent.AnsweredNo,
        timing: Timing,
    ): Transition =
        if (state == Prompting) {
            val until = event.now + timing.windowMillis(event.mode)
            Transition(Allowed(until), listOf(HideOverlay, ShowPill(until)))
        } else {
            Transition(state)
        }

    /** Rule 6. */
    private fun onAnsweredYes(state: GateState): Transition =
        if (state == Prompting) Transition(PickingDuration(), listOf(ShowDurationPicker)) else Transition(state)

    /** Rule 2 / 6: "Lock it now" mid-breath opens the picker, keeping what is left of the breath. */
    private fun onLockNowRequested(
        state: GateState,
        now: Long,
        timing: Timing,
    ): Transition =
        if (state is Breathing) {
            val remaining =
                (timing.breathDurationMillis - (now - state.startedAt)).coerceIn(
                    0L,
                    timing.breathDurationMillis,
                )
            Transition(PickingDuration(fromBreath = true, breathRemainingMs = remaining), listOf(ShowDurationPicker))
        } else {
            Transition(state)
        }

    /**
     * Rule 2 / 6: cancelling a picker opened from the breath resumes the breath with the time it had left, however long
     * the picker was open, so it never skips or shortens the breath. The Yes-path picker has no cancel.
     */
    private fun onPickerCancelled(
        state: GateState,
        now: Long,
        timing: Timing,
    ): Transition =
        if (state is PickingDuration && state.fromBreath) {
            val alreadyBreathed = timing.breathDurationMillis - state.breathRemainingMs
            Transition(Breathing(startedAt = now - alreadyBreathed), listOf(ShowBreath))
        } else {
            Transition(state)
        }

    /** Rule 6 / 9: the lock is persisted and the app (still in front) shows the lock screen. */
    private fun onLockStarted(
        state: GateState,
        until: Long,
    ): Transition =
        if (state is PickingDuration) {
            Transition(Locked(until), listOf(PersistLock(until), ShowLockScreen(until)))
        } else {
            Transition(state)
        }

    /**
     * Rule 5: an allowed window ending while in front breathes on the spot (one that ends while away waits for the
     * next entry, which breathes). Rule 8: a lock ending goes Idle and is
     * deleted, without a breath; if its lock screen is in front it stays up (Go home is the only way out) and the
     * next entry breathes.
     */
    private fun onTick(
        state: GateState,
        now: Long,
    ): Transition =
        when {
            state is Allowed && now >= state.until ->
                startBreath(now).let { it.copy(effects = listOf(HidePill) + it.effects) }
            state is Locked && !state.isActive(now) -> Transition(Idle, listOf(DeleteLock))
            else -> Transition(state)
        }
}

/**
 * Rule 6: a lock started from Home wins over whatever the gate was doing, an allowed window included, so the next
 * entry shows the lock screen. An overlay still up (only if the app is in front) becomes the lock screen. A lock
 * never gets shorter: one ending no later than the current lock is ignored. Already persisted, so no PersistLock.
 */
private fun onLockAdded(
    state: GateState,
    until: Long,
): Transition =
    when (state) {
        is Locked -> if (until > state.until) Transition(Locked(until)) else Transition(state)
        Idle -> Transition(Locked(until))
        is Allowed -> Transition(Locked(until), listOf(HidePill))
        is Breathing, Prompting, is PickingDuration -> Transition(Locked(until), listOf(ShowLockScreen(until)))
    }

private fun startBreath(now: Long) = Transition(Breathing(startedAt = now), listOf(ShowBreath))

private fun Locked.isActive(now: Long): Boolean = now < until
