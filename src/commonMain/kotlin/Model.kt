package app.hush.core

import kotlinx.serialization.Serializable

enum class LogMode { ONE_TAP, TIMER, AMOUNT, LIST }
enum class CountFrom { START, END }

@Serializable
data class AlarmConfig(
    val enabled: Boolean = false,
    val intervalMinutes: Int = 240,
    val countFrom: CountFrom = CountFrom.START,
    val headsUp: Boolean = false,
    val repeatIfIgnored: Boolean = true,
    // Both are null for "after the last one". New fields, not an enum: a phone on an older version ignores a
    // field it does not know, but cannot read a shared file holding a value it does not know.
    /** Minute of the day for a reminder at a set time, unless it is already logged by then. */
    val dailyAt: Int? = null,
    /** Set for "nothing logged for [intervalMinutes]". For nappies only a wet one counts. */
    val sinceLogged: Boolean? = null,
)

@Serializable
data class Child(
    val id: String,
    val name: String,
    val birthDate: String? = null, // yyyy-MM-dd
    val lastChangedAt: Long = 0,
    val deletedAt: Long? = null,
    val photo: String? = null, // small square JPEG, base64, so it travels inside backups
)

@Serializable
data class Tracker(
    val id: String,
    val name: String,
    val mode: LogMode,
    val icon: String,
    val unit: String? = null,
    val options: List<String> = emptyList(),
    val onHome: Boolean = true,
    val sortOrder: Int = 0,
    val alarm: AlarmConfig = AlarmConfig(),
    val lastChangedAt: Long = 0,
    val deletedAt: Long? = null,
) {
    /** A tap is not enough to log it: it needs a kind, a choice or a number. */
    val asks get() = id == BuiltIn.NAPPY || mode == LogMode.LIST || mode == LogMode.AMOUNT
}

/** Times are UTC epoch millis. A TIMER entry with no endAt is still running. */
@Serializable
data class Entry(
    val id: String,
    val childId: String,
    val trackerId: String,
    val startAt: Long,
    val endAt: Long? = null,
    val detail: String? = null,
    val amount: Double? = null,
    val unit: String? = null,
    val note: String? = null,
    val lastChangedAt: Long = 0,
    val deletedAt: Long? = null,
    val pausedAt: Long? = null,     // set while a running timer is paused
    val pausedMs: Long = 0,         // earlier pauses, already over
    val side: String? = null,       // "Left" or "Right": the side being timed now
    val sideSince: Long? = null,    // when that side started counting; null while paused
    val leftMs: Long = 0,
    val rightMs: Long = 0,
    val closedAt: Long? = null,     // when someone finished it, which is not always when it ended
    val run: Int = 0,               // goes up each time it is started again
)

/** Fixed ids so the built-in trackers line up across phones and backups. */
object BuiltIn {
    const val FEED = "feed"
    const val SLEEP = "sleep"
    const val NAPPY = "nappy"

    val defaults = listOf(
        Tracker(FEED, "Feed", LogMode.TIMER, "feed", sortOrder = 0, alarm = AlarmConfig(enabled = true, headsUp = true)),
        Tracker(SLEEP, "Sleep", LogMode.TIMER, "sleep", sortOrder = 1,
            alarm = AlarmConfig(intervalMinutes = 90, countFrom = CountFrom.END)),
        Tracker(NAPPY, "Nappy", LogMode.ONE_TAP, "nappy", sortOrder = 2),
    )
}
