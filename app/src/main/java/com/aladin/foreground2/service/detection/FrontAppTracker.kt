package com.aladin.foreground2.service.detection

/**
 * Works out the front app from activity lifecycle events. It keeps the set of activities that are resumed right now
 * (package + class): RESUMED adds one, PAUSED or STOPPED removes it. The front app is normally the most recently
 * resumed entry still in the set, with two rules on top:
 *
 * - **Handover.** A newly resumed app only takes over from the current front app once the current one has paused
 *   or stopped, or after it has been the newest entry for [handoverMillis] while the current one never paused. A
 *   real switch (Home, another app, the screen going off) always pauses the app being left. The home gesture doesn't:
 *   the launcher is resumed as soon as the swipe starts, and if the swipe is cancelled the launcher pauses again and
 *   the app below never paused or resumed. Waiting for the pause keeps that app in front throughout, so its breath
 *   stays up. The time limit covers two apps resumed at once (split screen) and a pause missing from the log.
 * - **Stale entries.** An entry that another app has taken over from (the current front app is some other package)
 *   and that then gets no event for [staleMillis] is dropped. If its pause went missing from the log, it would
 *   otherwise come back as the front app much later, once the apps in front of it pause. Entries of the current front
 *   app are never dropped, however old: a long YouTube session is still YouTube.
 *
 * When the set is empty (everything paused, e.g. the screen went off, or only this app is in front) the front app
 * stays what it was. Our own package is ignored entirely, so our overlay or own screens never count as leaving the
 * watched app below. The launcher and system UI are ordinary apps here, which is how leaving for Home is noticed.
 */
class FrontAppTracker(
    private val ownPackage: String,
    private val handoverMillis: Long = HANDOVER_MILLIS,
    private val staleMillis: Long = STALE_MILLIS,
) {
    var current: String? = null
        private set

    private data class Key(
        val packageName: String,
        val className: String?,
    )

    private class Entry(
        val resumedAt: Long,
        /** When another app took over as front from this one, while it stayed resumed; null if it hasn't. */
        var overtakenAt: Long? = null,
    )

    private val resumed = mutableMapOf<Key, Entry>()

    /** Events already applied (poll windows overlap), oldest dropped first. */
    private val seen = LinkedHashSet<ActivityEvent>()
    private var initialised = false

    /**
     * Feeds one poll's events (windows may overlap; events already seen are skipped). Every switch inside the batch
     * is reported in order with its event time, so a quick A -> B -> A between two polls still yields a leave and a
     * fresh entry. A switch made by [handoverMillis] running out is stamped [now]. The first batch only establishes
     * the current app, reported once at [now].
     */
    fun consume(
        events: List<ActivityEvent>,
        now: Long,
    ): List<FrontAppChanged> {
        val fresh = events.filter { it.packageName != ownPackage && seen.add(it) }.sortedBy { it.timestamp }
        while (seen.size > SEEN_MEMORY) seen.remove(seen.first())

        if (!initialised) {
            initialised = true
            fresh.forEach(::apply)
            current = front(now)
            resumed.forEach { (key, entry) -> if (key.packageName != current) entry.overtakenAt = now }
            return listOfNotNull(current?.let { FrontAppChanged(it, now) })
        }
        val changes = mutableListOf<FrontAppChanged>()
        fresh.forEach { event ->
            apply(event)
            switchTo(front(event.timestamp), event.timestamp)?.let(changes::add)
        }
        dropStale(now)
        switchTo(front(now), now)?.let(changes::add)
        return changes
    }

    /** The resumed set, newest first, for diagnostics. */
    fun describe(): String =
        resumed.entries
            .sortedByDescending { it.value.resumedAt }
            .joinToString(prefix = "[", postfix = "]") { (key, entry) ->
                "${key.packageName}/${key.className?.substringAfterLast('.')}@${entry.resumedAt}" +
                    (entry.overtakenAt?.let { " overtaken@$it" } ?: "")
            }

    private fun apply(event: ActivityEvent) {
        val key = Key(event.packageName, event.className)
        when (event.type) {
            ActivityEventType.Resumed -> resumed[key] = Entry(event.timestamp)
            ActivityEventType.Paused, ActivityEventType.Stopped -> {
                // A late pause from an earlier visit must not remove a newer resume of the same activity.
                val entry = resumed[key]
                if (entry != null && event.timestamp >= entry.resumedAt) resumed.remove(key)
            }
        }
    }

    /** Who is in front at [at], by the rules in the class doc. */
    private fun front(at: Long): String? {
        val newest = resumed.entries.maxByOrNull { it.value.resumedAt } ?: return current
        val candidate = newest.key.packageName
        val currentStillResumed = resumed.keys.any { it.packageName == current }
        val waiting = candidate != current && currentStillResumed && at - newest.value.resumedAt < handoverMillis
        return if (waiting) current else candidate
    }

    private fun switchTo(
        next: String?,
        at: Long,
    ): FrontAppChanged? {
        if (next == null || next == current) return null
        resumed.forEach { (key, entry) ->
            when (key.packageName) {
                next -> entry.overtakenAt = null
                current -> entry.overtakenAt = entry.overtakenAt ?: at
            }
        }
        current = next
        return FrontAppChanged(next, at)
    }

    private fun dropStale(now: Long) {
        resumed.entries.removeAll { (key, entry) ->
            val overtakenAt = entry.overtakenAt
            key.packageName != current && overtakenAt != null && now - overtakenAt >= staleMillis
        }
    }

    companion object {
        /** Longer than a held, then cancelled, home swipe; short enough for split screen to switch promptly. */
        const val HANDOVER_MILLIS = 10_000L

        /** An app overtaken this long ago without a single event since is no longer believed to be resumed. */
        const val STALE_MILLIS = 5 * 60_000L

        private const val SEEN_MEMORY = 2_000
    }
}
