package com.aladin.foreground2.service.detection

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val OWN = "com.aladin.foreground2"
private const val YOUTUBE = "com.google.android.youtube"
private const val LAUNCHER = "com.transsion.XOSLauncher"
private const val WHATSAPP = "com.whatsapp"

private const val MINUTE = 60_000L

private fun mainOf(pkg: String) =
    when (pkg) {
        YOUTUBE -> "com.google.android.apps.youtube.app.watchwhile.MainActivity"
        LAUNCHER -> "com.android.launcher3.uioverrides.QuickstepLauncher"
        WHATSAPP -> "com.whatsapp.HomeActivity"
        else -> "$pkg.Main"
    }

private fun resumed(
    pkg: String,
    at: Long,
    cls: String = mainOf(pkg),
) = ActivityEvent(pkg, cls, ActivityEventType.Resumed, at)

private fun paused(
    pkg: String,
    at: Long,
    cls: String = mainOf(pkg),
) = ActivityEvent(pkg, cls, ActivityEventType.Paused, at)

private fun stopped(
    pkg: String,
    at: Long,
    cls: String = mainOf(pkg),
) = ActivityEvent(pkg, cls, ActivityEventType.Stopped, at)

class FrontAppTrackerTest {
    private val tracker = FrontAppTracker(OWN).apply { consume(emptyList(), now = 0L) }

    /** YouTube resumed at 100 and reported, as after opening it from Home. */
    private fun inYouTube() {
        tracker.consume(listOf(paused(LAUNCHER, 90), resumed(YOUTUBE, 100)), now = 150)
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `first batch reports only the latest app, stamped now`() {
        val fresh = FrontAppTracker(OWN)
        val changes =
            fresh.consume(listOf(resumed(LAUNCHER, 10), paused(LAUNCHER, 15), resumed(YOUTUBE, 20)), now = 500)
        assertEquals(listOf(FrontAppChanged(YOUTUBE, 500)), changes)
        assertEquals(YOUTUBE, fresh.current)
    }

    @Test
    fun `first batch with nothing in it leaves the front unknown`() {
        val fresh = FrontAppTracker(OWN)
        assertTrue(fresh.consume(emptyList(), now = 500).isEmpty())
        assertNull(fresh.current)
        assertEquals(listOf(FrontAppChanged(YOUTUBE, 600)), fresh.consume(listOf(resumed(YOUTUBE, 600)), now = 700))
    }

    /** The exact sequence logged on the phone (Infinix X6871, XOS launcher, gesture navigation), 2026-12-05. */
    @Test
    fun `a cancelled home swipe keeps the app in front`() {
        val base = 1_796_475_495_841L
        val fresh = FrontAppTracker(OWN)
        fresh.consume(emptyList(), now = base - 1_000)

        // Opening YouTube from Home: the breath starts here.
        val open = fresh.consume(listOf(paused(LAUNCHER, base), resumed(YOUTUBE, base + 3)), now = base + 400)
        assertEquals(listOf(FrontAppChanged(YOUTUBE, base + 3)), open)
        fresh.consume(listOf(stopped(LAUNCHER, base + 388)), now = base + 800)

        // The swipe starts: the launcher resumes behind the gesture, YouTube is not paused. Nothing changes.
        assertTrue(fresh.consume(listOf(resumed(LAUNCHER, base + 14_680)), now = base + 14_900).isEmpty())
        assertEquals(YOUTUBE, fresh.current)

        // The swipe is cancelled: the launcher pauses and stops; YouTube gets no event at all.
        val cancel =
            fresh.consume(
                listOf(paused(LAUNCHER, base + 16_532), stopped(LAUNCHER, base + 16_535)),
                now = base + 16_900,
            )
        assertTrue(cancel.isEmpty())
        assertEquals(YOUTUBE, fresh.current)

        // And YouTube stays in front from then on.
        assertTrue(fresh.consume(emptyList(), now = base + 60_000).isEmpty())
        assertEquals(YOUTUBE, fresh.current)
    }

    @Test
    fun `a cancelled home swipe split across polls differently still changes nothing`() {
        inYouTube()
        val changes =
            tracker.consume(
                listOf(resumed(LAUNCHER, 1_000), paused(LAUNCHER, 2_000), stopped(LAUNCHER, 2_003)),
                now = 2_100,
            )
        assertTrue(changes.isEmpty())
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `a home press is a switch to the launcher once the app pauses`() {
        inYouTube()
        // The launcher can resume before the app below pauses (it does with the home gesture).
        assertTrue(tracker.consume(listOf(resumed(LAUNCHER, 1_000)), now = 1_100).isEmpty())
        val changes = tracker.consume(listOf(paused(YOUTUBE, 1_200), stopped(YOUTUBE, 1_500)), now = 1_600)
        assertEquals(listOf(FrontAppChanged(LAUNCHER, 1_200)), changes)
    }

    @Test
    fun `a home press with the pause first switches at the launcher's resume`() {
        inYouTube()
        val changes =
            tracker.consume(listOf(paused(YOUTUBE, 1_000), resumed(LAUNCHER, 1_050), stopped(YOUTUBE, 1_400)), 1_500)
        assertEquals(listOf(FrontAppChanged(LAUNCHER, 1_050)), changes)
    }

    @Test
    fun `switching to WhatsApp and back is a leave and a fresh entry`() {
        inYouTube()
        val toWhatsApp = tracker.consume(listOf(paused(YOUTUBE, 1_000), resumed(WHATSAPP, 1_100)), now = 1_200)
        assertEquals(listOf(FrontAppChanged(WHATSAPP, 1_100)), toWhatsApp)
        val back =
            tracker.consume(
                listOf(stopped(YOUTUBE, 1_300), paused(WHATSAPP, 5_000), resumed(YOUTUBE, 5_100)),
                now = 5_200,
            )
        assertEquals(listOf(FrontAppChanged(YOUTUBE, 5_100)), back)
    }

    @Test
    fun `quick round trip inside one poll is a leave and a fresh entry`() {
        inYouTube()
        val changes =
            tracker.consume(
                listOf(paused(YOUTUBE, 190), resumed(WHATSAPP, 200), paused(WHATSAPP, 290), resumed(YOUTUBE, 300)),
                now = 400,
            )
        assertEquals(listOf(FrontAppChanged(WHATSAPP, 200), FrontAppChanged(YOUTUBE, 300)), changes)
    }

    @Test
    fun `an app resumed alongside, with no pause, takes over after the handover time`() {
        inYouTube()
        assertTrue(tracker.consume(listOf(resumed(WHATSAPP, 1_000)), now = 1_500).isEmpty())
        val handoverAt = 1_000 + FrontAppTracker.HANDOVER_MILLIS
        assertTrue(tracker.consume(emptyList(), now = handoverAt - 1).isEmpty())
        assertEquals(listOf(FrontAppChanged(WHATSAPP, handoverAt)), tracker.consume(emptyList(), now = handoverAt))
    }

    @Test
    fun `an app overtaken recently comes back when the one in front pauses`() {
        inYouTube()
        tracker.consume(listOf(resumed(WHATSAPP, 1_000)), now = 1_000 + FrontAppTracker.HANDOVER_MILLIS)
        assertEquals(WHATSAPP, tracker.current)
        // Split screen: WhatsApp closes a minute later; YouTube was resumed the whole time.
        val changes = tracker.consume(listOf(paused(WHATSAPP, MINUTE)), now = MINUTE + 100)
        assertEquals(listOf(FrontAppChanged(YOUTUBE, MINUTE)), changes)
    }

    @Test
    fun `an app whose pause went missing is dropped once stale, so it doesn't come back later`() {
        inYouTube()
        // YouTube's pause never makes it into the log; WhatsApp takes over after the handover time.
        val takeover = 1_000 + FrontAppTracker.HANDOVER_MILLIS
        tracker.consume(listOf(resumed(WHATSAPP, 1_000)), now = takeover)
        tracker.consume(emptyList(), now = takeover + FrontAppTracker.STALE_MILLIS)
        // Much later WhatsApp pauses with nothing new resumed (e.g. our own screen opened): not YouTube.
        val changes = tracker.consume(listOf(paused(WHATSAPP, 20 * MINUTE)), now = 20 * MINUTE + 100)
        assertTrue(changes.isEmpty())
        assertEquals(WHATSAPP, tracker.current)
    }

    @Test
    fun `the app in front is never stale, however long ago it resumed`() {
        inYouTube()
        tracker.consume(emptyList(), now = 60 * MINUTE)
        // An hour of YouTube, then a cancelled home swipe.
        tracker.consume(listOf(resumed(LAUNCHER, 60 * MINUTE + 100)), now = 60 * MINUTE + 200)
        tracker.consume(listOf(paused(LAUNCHER, 60 * MINUTE + 2_000)), now = 60 * MINUTE + 2_100)
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `another activity of the same app is not a change`() {
        inYouTube()
        val changes =
            tracker.consume(listOf(resumed(YOUTUBE, 200, cls = "Watch"), paused(YOUTUBE, 210)), now = 250)
        assertTrue(changes.isEmpty())
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `own package never counts as leaving`() {
        inYouTube()
        assertTrue(tracker.consume(listOf(paused(YOUTUBE, 190), resumed(OWN, 200)), now = 250).isEmpty())
        assertTrue(tracker.consume(listOf(paused(OWN, 290), resumed(YOUTUBE, 300)), now = 350).isEmpty())
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `screen off pauses everything and the front app stays known`() {
        inYouTube()
        assertTrue(tracker.consume(listOf(paused(YOUTUBE, 1_000), stopped(YOUTUBE, 1_100)), now = 1_200).isEmpty())
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `events already seen in an overlapping window are skipped`() {
        inYouTube()
        val batch = listOf(paused(YOUTUBE, 190), resumed(LAUNCHER, 200))
        tracker.consume(batch, now = 250)
        val changes = tracker.consume(batch, now = 300)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `a late pause from an earlier visit doesn't remove a newer resume`() {
        inYouTube()
        tracker.consume(listOf(paused(YOUTUBE, 190), resumed(LAUNCHER, 200)), now = 250)
        tracker.consume(listOf(paused(LAUNCHER, 290), resumed(YOUTUBE, 300)), now = 350)
        // A YouTube pause stamped before its latest resume shows up late.
        assertTrue(tracker.consume(listOf(paused(YOUTUBE, 280)), now = 400).isEmpty())
        tracker.consume(listOf(resumed(LAUNCHER, 500)), now = 600)
        assertEquals(YOUTUBE, tracker.current)
    }

    @Test
    fun `out-of-order events are sorted by time`() {
        inYouTube()
        val changes = tracker.consume(listOf(resumed(LAUNCHER, 200), paused(YOUTUBE, 190)), now = 300)
        assertEquals(listOf(FrontAppChanged(LAUNCHER, 200)), changes)
    }
}
