package com.escala.intercom.audio

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** Sinais sonoros curtos e discretos, tocados no próprio fluxo de voz (logo, no capacete). */
enum class Tone {
    /** Transmissão ligada: dois bipes ascendentes. */
    TALK_ON,

    /** Transmissão desligada: dois bipes descendentes. */
    TALK_OFF,

    /** Link com o outro celular estabelecido: três bipes ascendentes rápidos. */
    LINK_UP,

    /** Link perdido: bipe grave e longo. */
    LINK_DOWN,

    /** O outro motociclista começou a falar: bipe curto e suave. */
    PEER_TALK
}

object ToneSynth {

    private data class Note(val freqHz: Double, val durationMs: Int, val gapAfterMs: Int = 40)

    private val patterns: Map<Tone, List<Note>> = mapOf(
        Tone.TALK_ON to listOf(Note(880.0, 70), Note(1320.0, 90, 0)),
        Tone.TALK_OFF to listOf(Note(1320.0, 70), Note(660.0, 90, 0)),
        Tone.LINK_UP to listOf(Note(660.0, 60), Note(880.0, 60), Note(1175.0, 90, 0)),
        Tone.LINK_DOWN to listOf(Note(440.0, 140, 60), Note(330.0, 220, 0)),
        Tone.PEER_TALK to listOf(Note(1000.0, 50, 0))
    )

    private val cache = HashMap<Tone, ShortArray>()

    /** PCM 16-bit mono na [sampleRate] informada; o resultado é memorizado. */
    @Synchronized
    fun render(tone: Tone, sampleRate: Int, amplitude: Float = 0.30f): ShortArray =
        cache.getOrPut(tone) { synthesize(patterns.getValue(tone), sampleRate, amplitude) }

    private fun synthesize(notes: List<Note>, sampleRate: Int, amplitude: Float): ShortArray {
        val total = notes.sumOf { (it.durationMs + it.gapAfterMs) * sampleRate / 1000 }
        val out = ShortArray(total)
        var pos = 0
        val peak = amplitude * Short.MAX_VALUE
        for (note in notes) {
            val n = note.durationMs * sampleRate / 1000
            // Rampa de 6 ms nas bordas evita estalos.
            val ramp = min(n / 2, 6 * sampleRate / 1000)
            for (i in 0 until n) {
                val env = when {
                    i < ramp -> i.toFloat() / ramp
                    i > n - ramp -> (n - i).toFloat() / ramp
                    else -> 1f
                }
                val s = sin(2.0 * PI * note.freqHz * i / sampleRate) * peak * env
                out[pos + i] = s.toInt().toShort()
            }
            pos += n + note.gapAfterMs * sampleRate / 1000
        }
        return out
    }
}
