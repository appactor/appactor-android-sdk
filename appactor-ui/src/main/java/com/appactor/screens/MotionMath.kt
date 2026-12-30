package com.appactor.screens

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure deterministic motion curve math.
 */
internal object MotionCurves {
    private const val BEZIER_EPSILON: Double = 1e-10
    private const val BEZIER_MAX_ITERATIONS: Int = 64
    private const val SPRING_ZETA: Double = 0.72
    private const val SPRING_OMEGA0: Double = 10.5

    private data class BezierCoeff(val a: Double, val b: Double, val c: Double)

    private val springNorm: Double = rawSpringResponse(1.0, SPRING_ZETA, SPRING_OMEGA0)

    private fun bezierCoefficients(p1: Double, p2: Double): BezierCoeff {
        val c = 3.0 * p1
        val b = 3.0 * (p2 - p1) - c
        val a = 1.0 - c - b
        return BezierCoeff(a, b, c)
    }

    private fun sampleBezier(coeff: BezierCoeff, u: Double): Double =
        ((coeff.a * u + coeff.b) * u + coeff.c) * u

    private fun sampleBezierDerivative(coeff: BezierCoeff, u: Double): Double =
        (3.0 * coeff.a * u + 2.0 * coeff.b) * u + coeff.c

    private fun evaluateCubicBezier(
        p1x: Double,
        p1y: Double,
        p2x: Double,
        p2y: Double,
        t: Double,
    ): Double {
        val xCoeff = bezierCoefficients(p1x, p2x)
        val yCoeff = bezierCoefficients(p1y, p2y)

        var lo = 0.0
        var hi = 1.0
        var u = t

        for (i in 0 until BEZIER_MAX_ITERATIONS) {
            val err = sampleBezier(xCoeff, u) - t
            if (abs(err) < BEZIER_EPSILON) break

            if (err < 0.0) lo = u else hi = u

            val derivative = sampleBezierDerivative(xCoeff, u)
            val candidate = if (abs(derivative) > 1e-12) u - err / derivative else Double.NaN
            u = if (candidate.isFinite() && candidate > lo && candidate < hi) {
                candidate
            } else {
                0.5 * (lo + hi)
            }
        }

        return sampleBezier(yCoeff, u)
    }

    private fun rawSpringResponse(s: Double, zeta: Double, omega0: Double): Double {
        val omegaD = omega0 * sqrt(1.0 - zeta * zeta)
        val decay = exp(-zeta * omega0 * s)
        return 1.0 - decay * (cos(omegaD * s) + ((zeta * omega0) / omegaD) * sin(omegaD * s))
    }

    /**
     * Evaluates a named [MotionCurve] at normalized progress [t], clamping `t <= 0 -> 0` and `t >= 1 -> 1`.
     */
    internal fun evaluateCurve(curve: MotionCurve, t: Double): Double {
        require(t.isFinite()) { "t must be a finite number" }
        if (t <= 0.0) return 0.0
        if (t >= 1.0) return 1.0

        return when (curve) {
            MotionCurve.LINEAR -> t
            MotionCurve.EASE_IN -> evaluateCubicBezier(0.42, 0.0, 1.0, 1.0, t)
            MotionCurve.EASE_OUT -> evaluateCubicBezier(0.0, 0.0, 0.58, 1.0, t)
            MotionCurve.EASE_IN_OUT -> evaluateCubicBezier(0.42, 0.0, 0.58, 1.0, t)
            MotionCurve.SPRING -> rawSpringResponse(t, SPRING_ZETA, SPRING_OMEGA0) / springNorm
        }
    }

    /**
     * Linear interpolation between [from] and [to] at [progress].
     */
    internal fun lerp(from: Double, to: Double, progress: Double): Double {
        require(from.isFinite()) { "from must be a finite number" }
        require(to.isFinite()) { "to must be a finite number" }
        require(progress.isFinite()) { "progress must be a finite number" }
        return from + (to - from) * progress
    }

    /**
     * Stateless seek sampler over normalized progress.
     */
    internal fun sampleProgress(
        elapsedMs: Double,
        delayMs: Double = 0.0,
        durationMs: Double,
        curve: MotionCurve = MotionCurve.EASE_OUT,
        loop: Boolean = false,
    ): Double {
        require(elapsedMs.isFinite()) { "elapsedMs must be a finite number" }
        require(delayMs.isFinite()) { "delayMs must be a finite number" }
        require(durationMs.isFinite()) { "durationMs must be a finite number" }
        require(delayMs >= 0.0) { "delayMs must be zero or greater" }
        require(durationMs > 0.0) { "durationMs must be greater than 0" }

        if (elapsedMs <= delayMs) return 0.0
        val active = elapsedMs - delayMs
        val t = if (loop) (active % durationMs) / durationMs else min(1.0, active / durationMs)
        return evaluateCurve(curve, t)
    }
}

/**
 * Hex color normalization and RGBA interpolation helpers.
 */
internal object MotionColorMath {
    private val hexRegex: Regex = Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")

    /**
     * Expands `#RGB`, `#RRGGBB`, or `#RRGGBBAA` into canonical uppercase `#RRGGBBAA`.
     */
    internal fun normalizeHexColor(value: String): String {
        val literal = value.trim()
        require(hexRegex.matches(literal)) { "Invalid color: $value" }
        val hex = literal.substring(1)
        val digits = if (hex.length == 3) {
            buildString(6) {
                for (ch in hex) {
                    append(ch)
                    append(ch)
                }
            }
        } else {
            hex
        }
        val withAlpha = if (digits.length == 6) "${digits}FF" else digits
        return "#${withAlpha.uppercase()}"
    }

    /**
     * Linearly interpolates between two hex colors at [progress], clamping each channel to `[0, 255]`.
     */
    internal fun interpolateHexColor(
        fromHex: String,
        toHex: String,
        progress: Double,
    ): String {
        require(progress.isFinite()) { "progress must be a finite number" }
        val from = normalizeHexColor(fromHex)
        val to = normalizeHexColor(toHex)
        if (progress == 0.0) return from
        if (progress == 1.0) return to

        val r = clampChannel(MotionCurves.lerp(channel(from, 1), channel(to, 1), progress))
        val g = clampChannel(MotionCurves.lerp(channel(from, 3), channel(to, 3), progress))
        val b = clampChannel(MotionCurves.lerp(channel(from, 5), channel(to, 5), progress))
        val a = clampChannel(MotionCurves.lerp(channel(from, 7), channel(to, 7), progress))

        return buildString(9) {
            append('#')
            appendHexByte(r)
            appendHexByte(g)
            appendHexByte(b)
            appendHexByte(a)
        }
    }

    private fun channel(canonicalHex: String, startIndex: Int): Double =
        canonicalHex.substring(startIndex, startIndex + 2).toInt(16).toDouble()

    // Half-up rounding towards +Infinity, then clamped to [0, 255].
    private fun clampChannel(value: Double): Int =
        floor(value + 0.5).toInt().coerceIn(0, 255)

    private fun StringBuilder.appendHexByte(value: Int) {
        val hex = value.toString(16).uppercase()
        if (hex.length == 1) append('0')
        append(hex)
    }
}

/**
 * Pure stateless `<Sequence>` keyframe sampler.
 */
internal object SequenceSampler {
    private val colorProperties: Set<String> = setOf("background", "color", "borderColor")
    private val unitProperties: Set<String> = setOf("opacity", "progress", "reveal")
    private val nonNegativeProperties: Set<String> = setOf(
        "width",
        "height",
        "cornerRadius",
        "scale",
        "scaleX",
        "scaleY",
    )

    /**
     * Samples [sequence] directly at [elapsedMs] under [scheme].
     * Negative [elapsedMs] clamps to `0`. Wraps modulo `totalDurationMs` only when `loop == true`.
     */
    internal fun sampleSequence(
        sequence: SequenceModel,
        elapsedMs: Double,
        scheme: MotionColorScheme = MotionColorScheme.LIGHT,
    ): SequenceSample {
        require(elapsedMs.isFinite()) { "elapsedMs must be a finite number" }
        val totalDurationMs = sequence.totalDurationMs
        val clampedElapsed = if (elapsedMs < 0.0) 0.0 else elapsedMs
        val sampleMs = if (totalDurationMs > 0.0) {
            if (sequence.loop) {
                clampedElapsed % totalDurationMs
            } else {
                min(totalDurationMs, clampedElapsed)
            }
        } else {
            0.0
        }
        return sampleSequenceAt(
            sequence = sequence,
            elapsedMs = clampedElapsed,
            sampleMs = sampleMs,
            scheme = scheme,
            maxPhaseIndex = Int.MAX_VALUE,
            forcedPhase = null,
        )
    }

    /**
     * Samples the settled Reduce Motion frame (`stillSampleMs`) without modulo wrapping,
     * so a looping sequence with `stillPhase == null` renders its final settled frame
     * rather than wrapping back to `t = 0`.
     */
    internal fun sampleStillSequence(
        sequence: SequenceModel,
        scheme: MotionColorScheme = MotionColorScheme.LIGHT,
    ): SequenceSample {
        val totalDurationMs = sequence.totalDurationMs
        val stillSampleMs = if (totalDurationMs <= 0.0) {
            0.0
        } else {
            (sequence.stillSampleMs ?: totalDurationMs).coerceIn(0.0, totalDurationMs)
        }
        val stillIdx = if (sequence.stillPhase == null) {
            -1
        } else {
            sequence.phases.indexOfFirst { it.name == sequence.stillPhase }
        }
        val forcedPhase = if (stillIdx >= 0) {
            sequence.phases[stillIdx].index to sequence.phases[stillIdx].name
        } else {
            null
        }
        return sampleSequenceAt(
            sequence = sequence,
            elapsedMs = stillSampleMs,
            sampleMs = stillSampleMs,
            scheme = scheme,
            maxPhaseIndex = if (stillIdx >= 0) stillIdx else Int.MAX_VALUE,
            forcedPhase = forcedPhase,
        )
    }

    private fun sampleSequenceAt(
        sequence: SequenceModel,
        elapsedMs: Double,
        sampleMs: Double,
        scheme: MotionColorScheme,
        maxPhaseIndex: Int,
        forcedPhase: Pair<Int, String>?,
    ): SequenceSample {
        val partStates = sequence.parts.map { part ->
            val state = LinkedHashMap<String, SequenceSampleValue>(part.initial.size)
            for ((prop, initialValue) in part.initial) {
                state[prop] = resolveValueForScheme(initialValue, scheme)
            }
            state
        }

        val phases = sequence.phases
        var i = 0
        while (i < phases.size && i <= maxPhaseIndex) {
            val phase = phases[i]
            for (track in phase.tracks) {
                if (sampleMs < track.startMs || (sampleMs == track.startMs && track.endMs > track.startMs)) {
                    continue
                }
                val partState = partStates.getOrNull(track.partIndex) ?: continue

                if (sampleMs >= track.endMs) {
                    val resolvedTo = resolveValueForScheme(track.to, scheme)
                    partState[track.property] = when (resolvedTo) {
                        is SequenceSampleValue.Number -> SequenceSampleValue.Number(
                            clampNumericValue(track.property, resolvedTo.value),
                        )
                        else -> resolvedTo
                    }
                    continue
                }

                val span = track.endMs - track.startMs
                val t = if (span <= 0.0) 1.0 else (sampleMs - track.startMs) / span
                val p = MotionCurves.evaluateCurve(track.curve, t)

                if (track.property in colorProperties) {
                    val fromHex = (resolveValueForScheme(track.from, scheme) as? SequenceSampleValue.Text)?.value
                    val toHex = (resolveValueForScheme(track.to, scheme) as? SequenceSampleValue.Text)?.value
                    if (fromHex != null && toHex != null) {
                        partState[track.property] = SequenceSampleValue.Text(
                            MotionColorMath.interpolateHexColor(fromHex, toHex, p),
                        )
                    }
                } else {
                    val from = (track.from as? SequenceValue.Number)?.value
                    val to = (track.to as? SequenceValue.Number)?.value
                    if (to != null) {
                        val value = if (from == null) to else MotionCurves.lerp(from, to, p)
                        partState[track.property] = SequenceSampleValue.Number(
                            clampNumericValue(track.property, value),
                        )
                    }
                }
            }
            i += 1
        }

        val byName = LinkedHashMap<String, Map<String, SequenceSampleValue>>(sequence.parts.size)
        for (idx in sequence.parts.indices) {
            byName[sequence.parts[idx].name] = partStates[idx]
        }

        val (phaseIndex, phaseName) = forcedPhase ?: activePhaseAt(phases, sampleMs, sequence.totalDurationMs)
        return SequenceSample(
            elapsedMs = elapsedMs,
            sampleMs = sampleMs,
            phaseIndex = phaseIndex,
            phaseName = phaseName,
            parts = partStates,
            byName = byName,
        )
    }

    private fun resolveValueForScheme(
        value: SequenceValue,
        scheme: MotionColorScheme,
    ): SequenceSampleValue = when (value) {
        is SequenceValue.Number -> SequenceSampleValue.Number(value.value)
        is SequenceValue.Text -> SequenceSampleValue.Text(value.value)
        is SequenceValue.AdaptiveColor -> SequenceSampleValue.Text(
            if (scheme == MotionColorScheme.LIGHT) value.light else value.dark,
        )
        SequenceValue.Null -> SequenceSampleValue.Null
    }

    private fun clampNumericValue(property: String, value: Double): Double = when (property) {
        in unitProperties -> value.coerceIn(0.0, 1.0)
        in nonNegativeProperties -> if (value < 0.0) 0.0 else value
        else -> value
    }

    private fun activePhaseAt(
        phases: List<SequencePhase>,
        sampleMs: Double,
        totalDurationMs: Double,
    ): Pair<Int, String?> {
        if (phases.isEmpty()) return -1 to null
        if (sampleMs >= totalDurationMs) {
            val last = phases.last()
            return last.index to last.name
        }
        for (phase in phases) {
            if (sampleMs >= phase.startMs && sampleMs < phase.endMs) {
                return phase.index to phase.name
            }
        }
        val last = phases.last()
        return last.index to last.name
    }
}
