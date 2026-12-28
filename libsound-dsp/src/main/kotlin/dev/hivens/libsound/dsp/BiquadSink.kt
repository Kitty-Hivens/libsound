package dev.hivens.libsound.dsp

import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Runs a second order filter over everything written through it.
 *
 * The coefficients come from a function of the format rather than from a
 * constructor argument, because every one of them depends on the sample rate
 * and the rate is not known until [open]. A consumer that reopens at another
 * rate gets a filter designed for that rate rather than one that quietly moved
 * its own cutoff.
 *
 * ```
 * BiquadSink(sink) { Biquad.highPass(it.sampleRate, 80.0) }
 * ```
 *
 * State is per channel and is dropped on a flush. That is the fourth decorator
 * rule and the one a filter can actually break: two poles hold roughly two
 * samples of the audio that came before, and a seek that leaves them in place
 * plays the old position into the new one.
 */
public class BiquadSink(
    inner: AudioSink,
    private val design: (AudioFormat) -> Biquad,
) : ProcessingSink(inner) {

    // Every one of these is written by [open] and read by whichever thread
    // writes audio, which is not required to be the same one. A volatile write
    // of the reference is also what publishes the array it points at.
    @Volatile
    private var coefficients: Biquad? = null

    @Volatile
    private var x1: FloatArray = FloatArray(0)

    @Volatile
    private var x2: FloatArray = FloatArray(0)

    @Volatile
    private var y1: FloatArray = FloatArray(0)

    @Volatile
    private var y2: FloatArray = FloatArray(0)

    /**
     * A flush asked for since the last buffer, applied by [process] before it
     * touches the histories.
     *
     * A flush comes from a control thread, often while the writing thread is
     * still filtering a buffer of the old position. Zeroed there, the histories
     * were written straight back by that buffer's last frames, and the old
     * position rang into the new one. Left as a request, it is taken up by the
     * next buffer, which is the first of the new position.
     */
    private val resetPending = AtomicBoolean(false)

    /** The filter currently running, or null before the first [open]. */
    public val filter: Biquad? get() = coefficients

    /** Designs the filter for this format, then opens the sink underneath. */
    override fun open(format: AudioFormat) {
        coefficients = design(format)
        x1 = FloatArray(format.channels)
        x2 = FloatArray(format.channels)
        y1 = FloatArray(format.channels)
        y2 = FloatArray(format.channels)
        super.open(format)
    }

    override fun reset() {
        resetPending.set(true)
    }

    override fun process(samples: FloatArray, frames: Int, channels: Int) {
        val filter = coefficients ?: return
        // Read once rather than per sample. Each is a volatile field and the
        // inner loop touches all four for every channel of every frame.
        val inputOne = x1
        val inputTwo = x2
        val outputOne = y1
        val outputTwo = y2
        if (inputOne.size < channels) return
        if (resetPending.getAndSet(false)) {
            inputOne.fill(0f)
            inputTwo.fill(0f)
            outputOne.fill(0f)
            outputTwo.fill(0f)
        }
        // Direct form I, which keeps the input and output histories apart and
        // is the shape the coefficients above are written for.
        for (frame in 0 until frames) {
            val base = frame * channels
            for (channel in 0 until channels) {
                val x0 = samples[base + channel]
                var y0 = filter.b0 * x0 + filter.b1 * inputOne[channel] + filter.b2 * inputTwo[channel] -
                    filter.a1 * outputOne[channel] - filter.a2 * outputTwo[channel]
                if (abs(y0) < AT_REST) y0 = 0f
                inputTwo[channel] = inputOne[channel]
                inputOne[channel] = x0
                outputTwo[channel] = outputOne[channel]
                outputOne[channel] = y0
                samples[base + channel] = y0
            }
        }
    }

    private companion object {
        /**
         * What the output is silence below, 400 dB under full scale.
         *
         * Left to itself the feedback does not reach zero. It ends on a number
         * too small to be normal, which rounds to itself from then on, and a
         * processor may take many times longer over each of those for as long as
         * the silence lasts.
         */
        const val AT_REST = 1e-20f
    }
}
