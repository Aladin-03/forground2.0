package com.aladin.foreground2.service.detection

import com.aladin.foreground2.core.config.Timing
import com.aladin.foreground2.core.data.repo.LockRepository
import com.aladin.foreground2.core.domain.FakeClock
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
import com.aladin.foreground2.core.domain.watch.WatchMode
import com.aladin.foreground2.core.domain.watch.WatchedApp
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private const val YOUTUBE = "com.google.android.youtube"
private const val INSTAGRAM = "com.instagram.android"
private const val LAUNCHER = "com.transsion.hilauncher"
private const val WHATSAPP = "com.whatsapp"
private const val FOREGROUND = "com.aladin.foreground2"
private const val START = 1_700_000_000_000L
private const val HOUR = 3_600_000L
private val TIMING =
    Timing(
        breathDurationMillis = 10_000L,
        mindfulWindowMillis = 60_000L,
        focusedWindowMillis = 30_000L,
        strictWindowMillis = 10_000L,
        pollIntervalMillis = 500L,
        permissionCheckIntervalMillis = 5_000L,
        widgetRefreshIntervalMillis = 300_000L,
        widgetMinRefreshIntervalMillis = 60_000L,
        sitThroughMillis = 20_000L,
    )

private fun watched(
    pkg: String,
    label: String,
    mode: WatchMode = WatchMode.MINDFUL,
) = WatchedApp(pkg, label, mode)

/** In-memory [LockRepository] with the same keep-the-later-end rule as the Room one. */
private class FakeLockRepository(
    private val clock: FakeClock,
) : LockRepository {
    val stored = mutableMapOf<String, Long>()

    override suspend fun activeLocks(): Map<String, Long> = stored.filterValues { it > clock.now }

    override fun observeLocks() = flowOf(stored.toMap())

    override suspend fun lock(
        packageName: String,
        unlockAtMillis: Long,
    ): Long = maxOf(unlockAtMillis, stored[packageName] ?: Long.MIN_VALUE).also { stored[packageName] = it }

    override suspend fun deleteEnded() {
        stored.values.removeAll { it <= clock.now }
    }
}

class GateCoordinatorTest {
    private val clock = FakeClock(now = START)
    private val locks = FakeLockRepository(clock)
    private val coordinator = GateCoordinator(TIMING, clock, locks)

    @BeforeEach
    fun watch() =
        runTest {
            coordinator.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(INSTAGRAM, "Instagram"))),
            )
        }

    private suspend fun front(
        pkg: String,
        at: Long = clock.now,
    ) = coordinator.handle(GateInput.FrontChanged(FrontAppChanged(pkg, at)))

    private suspend fun tick() = coordinator.handle(GateInput.Tick(clock.now))

    @Test
    fun `entering a watched app starts a breath`() =
        runTest {
            val updates = front(YOUTUBE)
            assertEquals(listOf(GateUpdate(YOUTUBE, Idle, Breathing(START), listOf(ShowBreath), "YouTube")), updates)
            assertEquals(Breathing(START), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `leaving for the launcher ends the breath`() =
        runTest {
            front(YOUTUBE)
            clock.advanceBy(3_000)
            val updates = front(LAUNCHER)
            assertEquals(listOf(GateUpdate(YOUTUBE, Breathing(START), Idle, listOf(HideOverlay), "YouTube")), updates)
        }

    @Test
    fun `unwatched apps are never touched`() =
        runTest {
            assertTrue(front(WHATSAPP).isEmpty())
            assertTrue(front(LAUNCHER).isEmpty())
            assertTrue(tick().isEmpty())
        }

    @Test
    fun `switching between two watched apps leaves one and enters the other`() =
        runTest {
            front(YOUTUBE)
            clock.advanceBy(1_000)
            val updates = front(INSTAGRAM)
            assertEquals(
                listOf(YOUTUBE to Idle, INSTAGRAM to Breathing(START + 1_000)),
                updates.map {
                    it.packageName to
                        it.to
                },
            )
        }

    @Test
    fun `coming back from another app is a fresh entry`() =
        runTest {
            front(YOUTUBE)
            clock.advanceBy(4_000)
            front(WHATSAPP)
            clock.advanceBy(1_000)
            front(YOUTUBE)
            assertEquals(Breathing(START + 5_000), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `ticks reach only the watched app in front and are silent when nothing changes`() =
        runTest {
            front(YOUTUBE)
            clock.advanceBy(500)
            assertTrue(tick().isEmpty())
            assertEquals(Breathing(START), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `unwatching the app mid-breath hides the overlay and forgets it`() =
        runTest {
            front(YOUTUBE)
            val updates = coordinator.handle(GateInput.WatchedChanged(listOf(watched(INSTAGRAM, "Instagram"))))
            assertEquals(listOf(GateUpdate(YOUTUBE, Breathing(START), Idle, listOf(HideOverlay), "YouTube")), updates)
            assertEquals(Idle, coordinator.stateOf(YOUTUBE))
            assertTrue(front(LAUNCHER).isEmpty())
        }

    @Test
    fun `a finished breath moves the app to the prompt`() =
        runTest {
            front(YOUTUBE)
            clock.advanceBy(TIMING.breathDurationMillis)
            val updates = coordinator.handle(GateInput.BreathFinished(YOUTUBE, clock.now))
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Breathing(START), Prompting, listOf(ShowPrompt), "YouTube")),
                updates,
            )
        }

    @Test
    fun `a breath finishing after the user left and came back is ignored`() =
        runTest {
            front(YOUTUBE)
            clock.advanceBy(3_000)
            front(LAUNCHER)
            front(YOUTUBE)
            clock.advanceBy(TIMING.breathDurationMillis - 3_000)
            assertTrue(coordinator.handle(GateInput.BreathFinished(YOUTUBE, clock.now)).isEmpty())
            assertEquals(Breathing(START + 3_000), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `a breath finishing for an unwatched app is ignored`() =
        runTest {
            assertTrue(coordinator.handle(GateInput.BreathFinished(WHATSAPP, clock.now)).isEmpty())
        }

    /** Enters [pkg] and lets the breath finish, leaving it on the prompt. */
    private suspend fun prompt(pkg: String) {
        front(pkg)
        clock.advanceBy(TIMING.breathDurationMillis)
        coordinator.handle(GateInput.BreathFinished(pkg, clock.now))
    }

    @Test
    fun `No hides the overlay and allows the app for the window`() =
        runTest {
            prompt(YOUTUBE)
            val updates = coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val until = clock.now + TIMING.mindfulWindowMillis
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Prompting, Allowed(until), listOf(HideOverlay, ShowPill(until)), "YouTube")),
                updates,
            )
        }

    @Test
    fun `an allowed window ending while in front breathes on the spot`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val until = clock.now + TIMING.mindfulWindowMillis
            clock.advanceBy(TIMING.mindfulWindowMillis - 1)
            assertTrue(tick().isEmpty())
            clock.advanceBy(1)
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Allowed(until), Breathing(until), listOf(HidePill, ShowBreath), "YouTube")),
                tick(),
            )
        }

    @Test
    fun `switching away and back within the window opens the app with no breath`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val until = clock.now + TIMING.mindfulWindowMillis
            clock.advanceBy(5_000)
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Allowed(until), Allowed(until), listOf(HidePill), "YouTube")),
                front(WHATSAPP),
            )
            // The window runs on while away; ticks for WhatsApp don't touch it, and nothing reconciles.
            clock.advanceBy(10_000)
            assertTrue(tick().isEmpty())
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Allowed(until), Allowed(until), listOf(ShowPill(until)), "YouTube")),
                front(YOUTUBE),
            )
        }

    @Test
    fun `coming back after the window ended breathes`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            front(LAUNCHER)
            clock.advanceBy(TIMING.mindfulWindowMillis)
            assertTrue(tick().isEmpty())
            val until = clock.now
            clock.advanceBy(1_000)
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Allowed(until), Breathing(clock.now), listOf(ShowBreath), "YouTube")),
                front(YOUTUBE),
            )
        }

    @Test
    fun `reconcile breathes for a watched app in front that is Idle with no overlay`() =
        runTest {
            // An entry the detector never reported: YouTube is in front before it is watched.
            coordinator.handle(GateInput.WatchedChanged(listOf(watched(INSTAGRAM, "Instagram"))))
            front(YOUTUBE)
            coordinator.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(INSTAGRAM, "Instagram"))),
            )
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Idle, Breathing(clock.now), listOf(ShowBreath), "YouTube")),
                tick(),
            )
            // Once breathing, it doesn't fire again.
            clock.advanceBy(TIMING.pollIntervalMillis)
            assertTrue(tick().isEmpty())
        }

    @Test
    fun `reconcile leaves allowed, locked and prompting apps alone`() =
        runTest {
            prompt(YOUTUBE)
            assertTrue(tick().isEmpty())
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            assertTrue(tick().isEmpty())
            front(INSTAGRAM)
            coordinator.handle(GateInput.LockStarted(INSTAGRAM, clock.now + HOUR))
            locks.lock(INSTAGRAM, clock.now + HOUR)
            coordinator.handle(GateInput.LocksChanged(locks.stored.toMap()))
            front(LAUNCHER)
            front(INSTAGRAM)
            clock.advanceBy(TIMING.pollIntervalMillis)
            assertTrue(tick().isEmpty())
        }

    @Test
    fun `Yes moves the app to the duration picker and leaving returns it to Idle`() =
        runTest {
            prompt(YOUTUBE)
            val updates = coordinator.handle(GateInput.AnsweredYes(YOUTUBE))
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Prompting, PickingDuration(), listOf(ShowDurationPicker), "YouTube")),
                updates,
            )
            assertEquals(
                listOf(GateUpdate(YOUTUBE, PickingDuration(), Idle, listOf(HideOverlay), "YouTube")),
                front(LAUNCHER),
            )
        }

    @Test
    fun `a second tap after answering is ignored`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            assertTrue(coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now)).isEmpty())
            assertTrue(coordinator.handle(GateInput.AnsweredYes(YOUTUBE)).isEmpty())
        }

    @Test
    fun `answers for an unwatched app are ignored`() =
        runTest {
            assertTrue(coordinator.handle(GateInput.AnsweredNo(WHATSAPP, clock.now)).isEmpty())
            assertTrue(coordinator.handle(GateInput.AnsweredYes(WHATSAPP)).isEmpty())
        }

    /** Takes [pkg] through breath, prompt and Yes, leaving it on the duration picker. */
    private suspend fun picker(pkg: String) {
        prompt(pkg)
        coordinator.handle(GateInput.AnsweredYes(pkg))
    }

    @Test
    fun `Start persists the lock and shows the lock screen`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + 2 * HOUR
            val updates = coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            assertEquals(
                listOf(
                    GateUpdate(
                        YOUTUBE,
                        PickingDuration(),
                        Locked(until),
                        listOf(PersistLock(until), ShowLockScreen(until)),
                        "YouTube",
                    ),
                ),
                updates,
            )
            assertEquals(mapOf(YOUTUBE to until), locks.stored)
        }

    @Test
    fun `a second Start is ignored and not persisted`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            assertTrue(coordinator.handle(GateInput.LockStarted(YOUTUBE, until + HOUR)).isEmpty())
            assertEquals(mapOf(YOUTUBE to until), locks.stored)
        }

    @Test
    fun `Start for an unwatched app is ignored`() =
        runTest {
            assertTrue(coordinator.handle(GateInput.LockStarted(WHATSAPP, clock.now + HOUR)).isEmpty())
            assertTrue(locks.stored.isEmpty())
        }

    @Test
    fun `starting a shorter lock over an existing one keeps the later end`() =
        runTest {
            picker(YOUTUBE)
            val existing = clock.now + 5 * HOUR
            locks.stored[YOUTUBE] = existing
            val updates = coordinator.handle(GateInput.LockStarted(YOUTUBE, clock.now + HOUR))
            assertEquals(
                listOf(
                    GateUpdate(
                        YOUTUBE,
                        PickingDuration(),
                        Locked(existing),
                        listOf(PersistLock(existing), ShowLockScreen(existing)),
                        "YouTube",
                    ),
                ),
                updates,
            )
            assertEquals(existing, locks.stored[YOUTUBE])
        }

    @Test
    fun `a restarted coordinator loads active locks and shows the lock screen on entry`() =
        runTest {
            val until = clock.now + HOUR
            locks.stored[YOUTUBE] = until
            locks.stored[INSTAGRAM] = clock.now - 1
            val restarted = GateCoordinator(TIMING, clock, locks)
            restarted.loadLocks()
            restarted.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(INSTAGRAM, "Instagram"))),
            )
            val updates = restarted.handle(GateInput.FrontChanged(FrontAppChanged(YOUTUBE, clock.now)))
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Locked(until), Locked(until), listOf(ShowLockScreen(until)), "YouTube")),
                updates,
            )
            assertEquals(Idle, restarted.stateOf(INSTAGRAM))
            assertEquals(mapOf(YOUTUBE to until), locks.stored)
        }

    @Test
    fun `reloading on a service restart in the same process drops in-memory gates but keeps locks`() =
        runTest {
            front(YOUTUBE)
            assertEquals(Breathing(START), coordinator.stateOf(YOUTUBE))
            val until = clock.now + HOUR
            locks.stored[INSTAGRAM] = until

            coordinator.loadLocks()
            coordinator.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(INSTAGRAM, "Instagram"))),
            )
            assertEquals(Idle, coordinator.stateOf(YOUTUBE))
            assertEquals(Locked(until), coordinator.stateOf(INSTAGRAM))
            // The detector starts over too, so the app in front is entered afresh: a new full breath.
            clock.advanceBy(TIMING.pollIntervalMillis)
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Idle, Breathing(clock.now), listOf(ShowBreath), "YouTube")),
                front(YOUTUBE),
            )
        }

    @Test
    fun `a lock ending under its lock screen is deleted without a breath, and the next entry breathes`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            clock.advanceBy(HOUR - 1)
            assertTrue(tick().isEmpty())
            clock.advanceBy(1)
            assertEquals(listOf(GateUpdate(YOUTUBE, Locked(until), Idle, listOf(DeleteLock), "YouTube")), tick())
            assertTrue(locks.stored.isEmpty())
            clock.advanceBy(TIMING.pollIntervalMillis)
            assertTrue(tick().isEmpty())
            assertEquals(listOf(GateUpdate(YOUTUBE, Idle, Idle, listOf(HideOverlay), "YouTube")), front(LAUNCHER))
            assertEquals(listOf(ShowBreath), front(YOUTUBE).single().effects)
        }

    @Test
    fun `a lock ending while its app is elsewhere is deleted on the next tick`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            front(INSTAGRAM)
            clock.advanceBy(HOUR)
            val updates = tick()
            assertEquals(GateUpdate(YOUTUBE, Locked(until), Idle, listOf(DeleteLock), "YouTube"), updates.first())
            assertTrue(locks.stored.isEmpty())
            assertEquals(Idle, coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `an unwatched app's ended lock is deleted on the next tick and forgotten`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            front(LAUNCHER)
            coordinator.handle(GateInput.WatchedChanged(listOf(watched(INSTAGRAM, "Instagram"))))
            clock.advanceBy(HOUR)
            assertTrue(tick().isEmpty())
            assertTrue(locks.stored.isEmpty())
            coordinator.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(INSTAGRAM, "Instagram"))),
            )
            assertEquals(Idle, coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `unwatching and rewatching a locked app keeps the lock`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            front(LAUNCHER)
            coordinator.handle(GateInput.WatchedChanged(listOf(watched(INSTAGRAM, "Instagram"))))
            coordinator.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(INSTAGRAM, "Instagram"))),
            )
            assertEquals(Locked(until), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `a lock from Home during an allowed window wins, so the next entry shows the lock screen`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val allowedUntil = clock.now + TIMING.mindfulWindowMillis
            front(FOREGROUND)
            val until = clock.now + HOUR
            locks.lock(YOUTUBE, until)
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Allowed(allowedUntil), Locked(until), listOf(HidePill), "YouTube")),
                coordinator.handle(GateInput.LocksChanged(locks.stored.toMap())),
            )
            clock.advanceBy(1_000)
            assertEquals(
                listOf(GateUpdate(YOUTUBE, Locked(until), Locked(until), listOf(ShowLockScreen(until)), "YouTube")),
                front(YOUTUBE),
            )
            // Still locked after the old window would have ended.
            clock.advanceBy(allowedUntil - clock.now)
            assertTrue(tick().isEmpty())
            assertEquals(Locked(until), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `a lock from Home while the app is still in an allowed window locks it`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val allowed = coordinator.stateOf(YOUTUBE)
            val until = clock.now + HOUR
            assertEquals(
                listOf(GateUpdate(YOUTUBE, allowed, Locked(until), listOf(HidePill), "YouTube")),
                coordinator.handle(GateInput.LocksChanged(mapOf(YOUTUBE to until))),
            )
        }

    @Test
    fun `the coordinator's own lock coming back from the table is ignored`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            assertTrue(coordinator.handle(GateInput.LocksChanged(locks.stored.toMap())).isEmpty())
            assertEquals(Locked(until), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `ended, shorter and deleted rows from the table are ignored`() =
        runTest {
            picker(YOUTUBE)
            val until = clock.now + 2 * HOUR
            coordinator.handle(GateInput.LockStarted(YOUTUBE, until))
            assertTrue(
                coordinator
                    .handle(GateInput.LocksChanged(mapOf(YOUTUBE to clock.now + HOUR, INSTAGRAM to clock.now - 1)))
                    .isEmpty(),
            )
            assertTrue(coordinator.handle(GateInput.LocksChanged(emptyMap())).isEmpty())
            assertEquals(Locked(until), coordinator.stateOf(YOUTUBE))
            assertEquals(Idle, coordinator.stateOf(INSTAGRAM))
        }

    @Test
    fun `a lock from Home for an unwatched app is kept for when it is watched`() =
        runTest {
            val until = clock.now + HOUR
            assertTrue(coordinator.handle(GateInput.LocksChanged(mapOf(WHATSAPP to until))).isEmpty())
            coordinator.handle(
                GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube"), watched(WHATSAPP, "WhatsApp"))),
            )
            assertEquals(Locked(until), coordinator.stateOf(WHATSAPP))
        }

    @Test
    fun `No opens the window of the app's own mode`() =
        runTest {
            coordinator.handle(
                GateInput.WatchedChanged(
                    listOf(
                        watched(YOUTUBE, "YouTube", WatchMode.STRICT),
                        watched(INSTAGRAM, "Instagram", WatchMode.FOCUSED),
                    ),
                ),
            )
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            assertEquals(Allowed(clock.now + TIMING.strictWindowMillis), coordinator.stateOf(YOUTUBE))
            prompt(INSTAGRAM)
            coordinator.handle(GateInput.AnsweredNo(INSTAGRAM, clock.now))
            assertEquals(Allowed(clock.now + TIMING.focusedWindowMillis), coordinator.stateOf(INSTAGRAM))
        }

    @Test
    fun `tightening mid-window keeps the running window and applies from the next one`() =
        runTest {
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val until = clock.now + TIMING.mindfulWindowMillis
            clock.advanceBy(5_000)

            val updates =
                coordinator.handle(
                    GateInput.WatchedChanged(
                        listOf(watched(YOUTUBE, "YouTube", WatchMode.STRICT), watched(INSTAGRAM, "Instagram")),
                    ),
                )
            assertTrue(updates.isEmpty())
            assertEquals(Allowed(until), coordinator.stateOf(YOUTUBE))

            // The old window runs to its end, past where a strict one would have ended.
            clock.advanceBy(TIMING.strictWindowMillis)
            assertTrue(tick().isEmpty())
            clock.advanceBy(until - clock.now)
            assertEquals(listOf(HidePill, ShowBreath), tick().single().effects)

            // The next window is the strict one.
            clock.advanceBy(TIMING.breathDurationMillis)
            coordinator.handle(GateInput.BreathFinished(YOUTUBE, clock.now))
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            assertEquals(Allowed(clock.now + TIMING.strictWindowMillis), coordinator.stateOf(YOUTUBE))
        }

    @Test
    fun `loosening mid-window doesn't extend the running window`() =
        runTest {
            coordinator.handle(GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube", WatchMode.STRICT))))
            prompt(YOUTUBE)
            coordinator.handle(GateInput.AnsweredNo(YOUTUBE, clock.now))
            val until = clock.now + TIMING.strictWindowMillis
            coordinator.handle(GateInput.WatchedChanged(listOf(watched(YOUTUBE, "YouTube", WatchMode.MINDFUL))))
            assertEquals(Allowed(until), coordinator.stateOf(YOUTUBE))
            clock.advanceBy(TIMING.strictWindowMillis)
            assertEquals(listOf(HidePill, ShowBreath), tick().single().effects)
        }

    @Test
    fun `a mode change during the breath doesn't restart it`() =
        runTest {
            front(YOUTUBE)
            val startedAt = clock.now
            clock.advanceBy(1_000)
            coordinator.handle(
                GateInput.WatchedChanged(
                    listOf(watched(YOUTUBE, "YouTube", WatchMode.FOCUSED), watched(INSTAGRAM, "Instagram")),
                ),
            )
            assertEquals(Breathing(startedAt), coordinator.stateOf(YOUTUBE))
        }
}
