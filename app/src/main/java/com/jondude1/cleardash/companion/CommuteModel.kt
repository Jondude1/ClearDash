package com.jondude1.cleardash.companion

import com.jondude1.cleardash.data.Geo
import java.util.Calendar

/**
 * The commute model (v4.1, Fix 3) — Jon's standing geography, known to the
 * app itself instead of re-derived by the brain on every drive:
 *
 *  • HOME anchor: Jon's house in Saegertown (≈41.7179, −80.1150).
 *  • WORK anchor: Edinboro (≈41.874, −80.494 — town-level on purpose).
 *
 * A weekday drive that starts near home between 06:30 and 08:30 and is
 * closing on Edinboro IS the morning commute to work; a weekday drive
 * that starts near Edinboro between 16:30 and 19:30 and is closing on
 * home IS the evening commute home. Anchor-to-anchor progress alone
 * (start near one anchor, measurably closing on the other) classifies at
 * any hour as the weaker signal. The classification is stated to the
 * brain AS FACT in the system prompt, with a hard rule: never ask whether
 * a classified commute is a standard commute or a trip somewhere new —
 * Atlas knows this drive; he greets and acts accordingly. Unclassified
 * drives stay neutral.
 */
object CommuteModel {
    const val HOME_LAT = 41.7179
    const val HOME_LON = -80.1150
    const val WORK_LAT = 41.874
    const val WORK_LON = -80.494

    /** How near the trip's start must be to an anchor to count as "from there". */
    private const val HOME_RADIUS_M = 3_000.0
    private const val WORK_RADIUS_M = 5_000.0 // town-level: anywhere in Edinboro

    /** Progress toward the far anchor that counts as "closing on it". */
    private const val CLOSING_M = 1_000.0

    enum class Kind(val fact: String) {
        MORNING_COMMUTE("This drive: Jon's morning commute, home → work in Edinboro."),
        EVENING_COMMUTE("This drive: Jon's evening commute, work in Edinboro → home to Saegertown."),
        TO_WORK("This drive: Jon is driving from home toward work in Edinboro, on his commute route."),
        TO_HOME("This drive: Jon is driving from Edinboro toward home in Saegertown, on his commute route."),
    }

    data class Classification(val kind: Kind, val strong: Boolean)

    /**
     * Classifies the current drive from its start anchor and live progress.
     * All four inputs are the car's own GPS; any missing fix → unclassified.
     */
    fun classify(
        startLat: Double?,
        startLon: Double?,
        lat: Double?,
        lon: Double?,
        now: Long = System.currentTimeMillis(),
    ): Classification? {
        if (startLat == null || startLon == null || lat == null || lon == null) return null
        val startedNearHome = Geo.distanceM(startLat, startLon, HOME_LAT, HOME_LON) < HOME_RADIUS_M
        val startedNearWork = Geo.distanceM(startLat, startLon, WORK_LAT, WORK_LON) < WORK_RADIUS_M
        if (!startedNearHome && !startedNearWork) return null
        val closingOnWork = Geo.distanceM(lat, lon, WORK_LAT, WORK_LON) <
            Geo.distanceM(startLat, startLon, WORK_LAT, WORK_LON) - CLOSING_M
        val closingOnHome = Geo.distanceM(lat, lon, HOME_LAT, HOME_LON) <
            Geo.distanceM(startLat, startLon, HOME_LAT, HOME_LON) - CLOSING_M

        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val weekday = cal.get(Calendar.DAY_OF_WEEK) in Calendar.MONDAY..Calendar.FRIDAY
        val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

        // Strong: the full pattern — weekday, commute window, right start
        // anchor, measurably closing on the far anchor.
        if (weekday && minuteOfDay in (6 * 60 + 30)..(8 * 60 + 30) && startedNearHome && closingOnWork) {
            return Classification(Kind.MORNING_COMMUTE, strong = true)
        }
        if (weekday && minuteOfDay in (16 * 60 + 30)..(19 * 60 + 30) && startedNearWork && closingOnHome) {
            return Classification(Kind.EVENING_COMMUTE, strong = true)
        }
        // Weaker: anchor-to-anchor progress regardless of the window — the
        // car is plainly travelling the commute route, whichever way.
        if (startedNearHome && closingOnWork &&
            Geo.distanceM(lat, lon, WORK_LAT, WORK_LON) < Geo.distanceM(lat, lon, HOME_LAT, HOME_LON)
        ) {
            return Classification(Kind.TO_WORK, strong = false)
        }
        if (startedNearWork && closingOnHome &&
            Geo.distanceM(lat, lon, HOME_LAT, HOME_LON) < Geo.distanceM(lat, lon, WORK_LAT, WORK_LON)
        ) {
            return Classification(Kind.TO_HOME, strong = false)
        }
        return null
    }
}
