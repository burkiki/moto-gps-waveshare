package top.maler.motogps.nav

import kotlin.math.roundToInt
import top.maler.motogps.core.NavCoreSnapshot
import top.maler.motogps.model.ManeuverType
import top.maler.motogps.model.RoutePlan

/**
 * Decides what to say and when, from NavCore snapshots. Pure logic, no audio:
 * one early announcement per maneuver ("In 600 meters, turn right…"), one just
 * before it, and a short notice after a reroute. Thresholds grow with speed so
 * a motorway exit is announced far enough ahead at 100 km/h.
 */
class VoicePromptPlanner(private val phrases: Phrases) {
    interface Phrases {
        /** "In 600 meters, turn right". [kilometers] is set at 1 km and more. */
        fun inDistance(meters: Int, kilometers: Double?, text: String): String
        val rerouted: String
    }

    private var routeId = ""
    private var maneuverId = -1L
    private var announcedFar = false
    private var announcedNear = false
    private var rerouted = false

    fun reset() {
        routeId = ""
        maneuverId = -1
        announcedFar = false
        announcedNear = false
        rerouted = false
    }

    /** The text to speak now, or null. */
    fun next(snapshot: NavCoreSnapshot, plan: RoutePlan?): String? {
        if (snapshot.stateName != "navigating") return null
        if (snapshot.routeId.isNotEmpty() && snapshot.routeId != routeId) {
            if (routeId.isNotEmpty()) rerouted = true
            routeId = snapshot.routeId
            maneuverId = -1
        }
        val maneuver = plan?.takeIf { it.routeId == snapshot.routeId && snapshot.hasNextManeuver }
            ?.maneuvers?.firstOrNull { it.id == snapshot.maneuverId }
            ?: return consumeReroute(null)
        if (maneuver.id != maneuverId) {
            maneuverId = maneuver.id
            announcedFar = false
            announcedNear = false
        }
        val distanceM = snapshot.distanceToManeuverM
        val speedMps = snapshot.speedMps.coerceAtLeast(0.0)
        val nearM = (speedMps * NEAR_SECONDS).coerceIn(MIN_NEAR_M, MAX_NEAR_M)
        val farM = when {
            speedMps >= 22.0 -> 1_500.0 // ~80 km/h and up
            speedMps >= 14.0 -> 700.0 // ~50 km/h
            else -> 350.0
        }
        val prompt = when {
            !announcedNear && distanceM <= nearM -> {
                announcedNear = true
                announcedFar = true
                maneuver.verbalPre.ifEmpty { maneuver.instruction }
            }
            // A plain "continue" is only worth saying once, close by.
            !announcedFar && distanceM <= farM && distanceM > nearM + FAR_NEAR_GAP_M &&
                maneuver.type != ManeuverType.CONTINUE -> {
                announcedFar = true
                val text = maneuver.verbalAlert.ifEmpty { maneuver.instruction }
                if (text.isEmpty()) null else phrases.inDistance(roundedMeters(distanceM), roundedKilometers(distanceM), lowerFirst(text))
            }
            else -> null
        }
        return consumeReroute(prompt?.takeIf { it.isNotBlank() })
    }

    private fun consumeReroute(prompt: String?): String? {
        if (!rerouted) return prompt
        rerouted = false
        return listOfNotNull(phrases.rerouted, prompt).joinToString(" ")
    }

    companion object {
        private const val NEAR_SECONDS = 8.0
        private const val MIN_NEAR_M = 60.0
        private const val MAX_NEAR_M = 250.0
        private const val FAR_NEAR_GAP_M = 150.0

        /** 50 m steps below 300 m, 100 m steps up to 1 km. */
        fun roundedMeters(distanceM: Double): Int = when {
            distanceM < 300 -> ((distanceM / 50).roundToInt() * 50).coerceAtLeast(50)
            else -> (distanceM / 100).roundToInt() * 100
        }

        /** Half-kilometre steps from 1 km, else null. */
        fun roundedKilometers(distanceM: Double): Double? =
            if (distanceM < 950) null else (distanceM / 500).roundToInt() / 2.0

        /** "Turn right" → "turn right", but keeps "A12 …" and "N" + "W" acronyms. */
        fun lowerFirst(text: String): String =
            if (text.length >= 2 && text[0].isUpperCase() && text[1].isLowerCase()) text[0].lowercase() + text.substring(1) else text
    }
}
