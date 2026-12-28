package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * Scheduling for "Update modules automatically": a daily window the user picks (start time,
 * length of 1 to 6 hours, days of the week), once per day. Free of Android so it can be tested.
 *
 * Days are ISO numbers, 1 = Monday to 7 = Sunday. A window belongs to the date it starts on, so
 * one that runs past midnight is still "Friday's" on Saturday morning and runs at most once.
 */
object AutoUpdateCore {
    const val MIN_HOURS = 1
    const val MAX_HOURS = 6
    const val DEFAULT_START = "03:00"
    const val DEFAULT_HOURS = 2
    /** Installs that never touched the switch update their modules by themselves; a saved choice always wins. */
    const val DEFAULT_ENABLED = true
    /** A new major version can change a module's data for good, so by default it waits for a tap on Update. */
    const val DEFAULT_MAJOR = false
    /** Below this, unplugged, an update could run the phone flat half way. */
    const val MIN_BATTERY = 30
    /** A new image is unpacked beside the old one before it replaces it. */
    const val MIN_FREE_MB = 2048L
    val ALL_DAYS: Set<Int> = (1..7).toSet()

    /** [major]: also install new major versions unattended (see [majorJump]). */
    data class Schedule(val enabled: Boolean, val startMinute: Int, val hours: Int, val days: Set<Int>, val major: Boolean = DEFAULT_MAJOR) {
        fun toJson(): JSONObject = JSONObject().put("enabled", enabled).put("start", formatTime(startMinute))
            .put("hours", hours).put("days", JSONArray(days.sorted())).put("major", major)
    }

    /** "HH:MM" (24 hours) as minutes after midnight, or null. */
    fun parseTime(text: String?): Int? {
        val m = Regex("([01]?\\d|2[0-3]):([0-5]\\d)").matchEntire(text?.trim().orEmpty()) ?: return null
        return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
    }

    fun formatTime(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

    fun validHours(hours: Int) = hours in MIN_HOURS..MAX_HOURS

    /** "1,2,5" as a set; anything out of range or not a number is dropped, and an empty or missing list is every day. */
    fun parseDays(text: String?): Set<Int> {
        val days = text.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 }.toSet()
        return days.ifEmpty { ALL_DAYS }
    }

    fun formatDays(days: Set<Int>) = days.sorted().joinToString(",")

    /** Days from a JSON array; null when it isn't an array of 1..7 or has no day (a window on no day never runs). */
    fun daysFromJson(value: Any?): Set<Int>? {
        val arr = value as? JSONArray ?: return null
        val out = HashSet<Int>()
        for (i in 0 until arr.length()) {
            val d = (arr.opt(i) as? Int) ?: return null
            if (d !in 1..7) return null
            out += d
        }
        return out.takeIf { it.isNotEmpty() }
    }

    /** Builds a schedule from a posted body over [current]; the second value is an error for the user, or null. */
    fun apply(current: Schedule, body: JSONObject): Pair<Schedule, String?> {
        var enabled = current.enabled
        var start = current.startMinute
        var hours = current.hours
        var days = current.days
        var major = current.major
        if (body.has("enabled")) {
            enabled = body.opt("enabled") as? Boolean ?: return current to "Invalid automatic update preference"
        }
        if (body.has("major")) {
            major = body.opt("major") as? Boolean ?: return current to "Invalid automatic update preference"
        }
        if (body.has("start")) {
            start = parseTime(body.opt("start") as? String) ?: return current to "Enter the start time as HH:MM, like 03:00"
        }
        if (body.has("hours")) {
            hours = body.opt("hours") as? Int ?: return current to "Choose a window of $MIN_HOURS to $MAX_HOURS hours"
            if (!validHours(hours)) return current to "Choose a window of $MIN_HOURS to $MAX_HOURS hours"
        }
        if (body.has("days")) {
            days = daysFromJson(body.opt("days")) ?: return current to "Choose at least one day"
        }
        return Schedule(enabled, start, hours, days, major) to null
    }

    /**
     * The date whose window is open at [now] and hasn't run yet ([lastRunDate], an ISO date), or null.
     * Today's and yesterday's windows are both looked at, since a window may cross midnight.
     * The window's start and end are real instants, so a daylight saving change inside it (or at
     * its start time, which then moves to the first valid time after the gap) neither skips the
     * day nor runs it twice.
     */
    fun dueDay(now: ZonedDateTime, s: Schedule, lastRunDate: String?): LocalDate? {
        if (!s.enabled || s.days.isEmpty()) return null
        for (date in listOf(now.toLocalDate(), now.toLocalDate().minusDays(1))) {
            if (date.dayOfWeek.value !in s.days || date.toString() == lastRunDate) continue
            val start = ZonedDateTime.of(date, LocalTime.of(s.startMinute / 60, s.startMinute % 60), now.zone)
            val end = start.plus(Duration.ofHours(s.hours.toLong()))
            if (!now.isBefore(start) && now.isBefore(end)) return date
        }
        return null
    }

    /** An outdated module, as the unattended update sees it. */
    class Candidate(val id: String, val name: String, val kind: String, val installed: String?, val available: String?)

    /** What an unattended run updates, and what it leaves for the user. */
    class Selection(val ids: List<String>, val heldMajor: List<Candidate>, val needAlpine: Boolean)

    private val MAJOR = Regex("[vV]?(\\d{1,5})(?:[.\\-+_].*)?")
    /** 2026.12 and the like: the first number is a date, not a major version. */
    private const val FIRST_YEAR = 1990

    /** The major version in "v4.0.1", "10.11.4-r0" or "14-alpine"; null for a digest, a word or a calendar version. */
    fun major(version: String?): Int? =
        version?.trim()?.let { MAJOR.matchEntire(it) }?.groupValues?.get(1)?.toInt()?.takeIf { it < FIRST_YEAR }

    /** True when both versions have a major number and the new one's is higher. Unknown versions are never a jump. */
    fun majorJump(installed: String?, available: String?): Boolean {
        val from = major(installed) ?: return false
        val to = major(available) ?: return false
        return to > from
    }

    /**
     * Picks what to update from the [outdated] modules. Left out:
     * - user containers (`oci-remote`): a moved tag is new code from a third party, so the user starts that update;
     * - `apk` modules while the Alpine branch migration waits for a confirmation nobody is there to give;
     * - new major versions, unless [major] is on. Not for `apk` modules: `apk upgrade` moves every
     *   package together, so one can't be held back, and an Alpine branch keeps its versions stable.
     */
    fun select(outdated: List<Candidate>, alpineMigrationPending: Boolean, major: Boolean): Selection {
        val own = outdated.filter { it.kind != "oci-remote" }
        val (blocked, free) = own.partition { AlpineBranchCore.confirmationRequired(alpineMigrationPending, listOf(it.kind), false) }
        val (held, go) = free.partition { !major && it.kind != "apk" && majorJump(it.installed, it.available) }
        return Selection(go.map { it.id }, held, blocked.isNotEmpty())
    }

    /** Why this is a bad moment for an unattended update, or null. The window's next minute tries again. */
    fun deferReason(batteryPercent: Int, charging: Boolean, hot: Boolean, freeMb: Long): String? = when {
        hot -> "the phone is too hot"
        !charging && batteryPercent in 0 until MIN_BATTERY -> "the battery is at $batteryPercent% and not charging"
        freeMb in 0 until MIN_FREE_MB -> "only $freeMb MB of storage is free (needs $MIN_FREE_MB MB)"
        else -> null
    }
}
