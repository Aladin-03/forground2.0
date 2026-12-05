package com.aladin.foreground2.service.detection

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import com.aladin.foreground2.core.logging.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The lifecycle events the front-app tracker reads. */
enum class ActivityEventType { Resumed, Paused, Stopped }

/** Activity [className] of [packageName] was resumed, paused or stopped at [timestamp] (epoch ms). */
data class ActivityEvent(
    val packageName: String,
    val className: String?,
    val type: ActivityEventType,
    val timestamp: Long,
)

/** Reads activity lifecycle events from the system's usage log. */
fun interface UsageEventSource {
    /** Resumed, paused and stopped events with `from <= timestamp < to`, oldest first. */
    fun activityEvents(
        from: Long,
        to: Long,
    ): List<ActivityEvent>
}

@Singleton
class UsageStatsEventSource
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : UsageEventSource {
        private val usageStats = context.getSystemService(UsageStatsManager::class.java)

        /** Diagnostics: raw events already logged (poll windows overlap), oldest dropped first. */
        private val loggedRaw = LinkedHashSet<String>()

        override fun activityEvents(
            from: Long,
            to: Long,
        ): List<ActivityEvent> {
            // Null while the user is still locked after boot (credential-encrypted storage unavailable).
            val events = usageStats.queryEvents(from, to) ?: return emptyList()
            val event = UsageEvents.Event()
            return buildList {
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    if (Log.diag) logRaw(event, from, to)
                    val type =
                        when (event.eventType) {
                            UsageEvents.Event.ACTIVITY_RESUMED -> ActivityEventType.Resumed
                            UsageEvents.Event.ACTIVITY_PAUSED -> ActivityEventType.Paused
                            UsageEvents.Event.ACTIVITY_STOPPED -> ActivityEventType.Stopped
                            else -> null
                        }
                    if (type != null) add(ActivityEvent(event.packageName, event.className, type, event.timeStamp))
                }
            }
        }

        private fun logRaw(
            event: UsageEvents.Event,
            from: Long,
            to: Long,
        ) {
            val key = "${event.timeStamp}|${event.eventType}|${event.packageName}|${event.className}"
            if (!loggedRaw.add(key)) return
            if (loggedRaw.size > RAW_LOG_MEMORY) loggedRaw.remove(loggedRaw.first())
            Log.d(Log.Area.Detect) {
                "raw ts=${event.timeStamp} type=${typeName(event.eventType)} pkg=${event.packageName} " +
                    "cls=${event.className} window=[$from,$to) lag=${to - event.timeStamp}"
            }
        }

        private fun typeName(type: Int): String = RAW_TYPE_NAMES[type] ?: "TYPE_$type"

        private companion object {
            const val RAW_LOG_MEMORY = 2_000

            @Suppress("MagicNumber")
            val RAW_TYPE_NAMES =
                mapOf(
                    1 to "ACTIVITY_RESUMED",
                    2 to "ACTIVITY_PAUSED",
                    5 to "CONFIGURATION_CHANGE",
                    7 to "USER_INTERACTION",
                    8 to "SHORTCUT_INVOCATION",
                    10 to "NOTIFICATION_SEEN",
                    11 to "STANDBY_BUCKET_CHANGED",
                    12 to "NOTIFICATION_INTERRUPTION",
                    15 to "SCREEN_INTERACTIVE",
                    16 to "SCREEN_NON_INTERACTIVE",
                    17 to "KEYGUARD_SHOWN",
                    18 to "KEYGUARD_HIDDEN",
                    19 to "FOREGROUND_SERVICE_START",
                    20 to "FOREGROUND_SERVICE_STOP",
                    23 to "ACTIVITY_STOPPED",
                    24 to "ACTIVITY_DESTROYED",
                    26 to "DEVICE_SHUTDOWN",
                    27 to "DEVICE_STARTUP",
                )
        }
    }
