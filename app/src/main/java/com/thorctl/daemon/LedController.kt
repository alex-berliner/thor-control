package com.thorctl.daemon

import com.thorctl.shared.LedState
import com.thorctl.shared.Proto
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Joystick ring lights: /sys/class/leds/{left,right}:stick:{0..3}, multicolor class devices
 * (multi_intensity "R G B", brightness 0..255). Writes go over I2C (~0.5 ms each), so animations
 * run at 25 fps and only changed values are written. "Match screen" samples a screen 5 times a
 * second ([ScreenColor]; with both screens they take turns) and eases the lights toward its color.
 */
internal class LedController(
    /** Display ids to sample for a match-screen source; empty while that screen is off. */
    private val ambientDisplays: (String) -> IntArray = { IntArray(0) },
) : Thread("leds") {
    private val left = list("left:stick")
    private val right = list("right:stick")
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val lastWritten = HashMap<String, String>()
    private val screen = ScreenColor()
    private val acc = ScreenColor.Acc()

    /** Latest sample of each source screen; "both" samples one screen per frame, in turns. */
    private val perDisplay = HashMap<Int, ScreenColor.Acc>()
    private var frame = 0

    // Smoothed match-screen color (0..255 per channel); negative until the first sample.
    private var ar = -1f
    private var ag = 0f
    private var ab = 0f

    @Volatile
    private var state = LedState()

    @Volatile
    private var awake = true

    @Volatile
    private var dirty = true

    val available: Boolean get() = left.isNotEmpty() || right.isNotEmpty()

    private fun list(prefix: String): List<String> =
        File("/sys/class/leds").listFiles()
            ?.filter { it.name == prefix || it.name.startsWith("$prefix:") }
            ?.map { it.path }
            ?.sorted()
            ?: emptyList()

    fun apply(s: LedState) {
        lock.withLock {
            state = s
            dirty = true
            changed.signalAll()
        }
    }

    fun setAwake(value: Boolean) {
        if (awake == value) return
        lock.withLock {
            awake = value
            dirty = true
            changed.signalAll()
        }
    }

    /** Re-write everything on the next frame (e.g. after another app touched the nodes). */
    fun invalidate() {
        lock.withLock {
            lastWritten.clear()
            dirty = true
            changed.signalAll()
        }
    }

    private fun writeLed(path: String, rgb: Int, brightness: Int) {
        val mi = "${(rgb shr 16) and 0xFF} ${(rgb shr 8) and 0xFF} ${rgb and 0xFF}"
        if (lastWritten["$path/mi"] != mi && Sys.write("$path/multi_intensity", mi)) lastWritten["$path/mi"] = mi
        val b = brightness.coerceIn(0, 255).toString()
        if (lastWritten["$path/b"] != b && Sys.write("$path/brightness", b)) lastWritten["$path/b"] = b
    }

    private fun allOff() {
        (left + right).forEach { writeLed(it, 0, 0) }
    }

    override fun run() {
        val start = System.nanoTime()
        while (true) {
            try {
                val s = state
                val on = s.lit && (awake || !s.offWhenAsleep)
                val ambient = on && s.ambient != LedState.AMBIENT_OFF
                val animated = on && (s.mode != Proto.LED_SOLID || ambient)
                if (!ambient) {
                    ar = -1f
                    perDisplay.clear()
                }
                if (!on) {
                    allOff()
                } else if (ambient) {
                    ambientFrame(s)
                } else {
                    val t = (System.nanoTime() - start) / 1e9 * s.speed
                    when (s.mode) {
                        Proto.LED_BREATHE -> {
                            val phase = 0.5 - 0.5 * cos(2 * PI * t / 3.0)
                            val b = (s.brightness * (0.06 + 0.94 * phase)).roundToInt()
                            left.forEach { writeLed(it, s.left, b) }
                            right.forEach { writeLed(it, s.rightColor, b) }
                        }
                        Proto.LED_RAINBOW -> {
                            val base = (t * 90.0) % 360.0
                            left.forEachIndexed { i, p -> writeLed(p, hue(base + i * 90.0), s.brightness) }
                            right.forEachIndexed { i, p -> writeLed(p, hue(base + 45.0 + i * 90.0), s.brightness) }
                        }
                        else -> {
                            left.forEach { writeLed(it, s.left, s.brightness) }
                            right.forEach { writeLed(it, s.rightColor, s.brightness) }
                        }
                    }
                }
                lock.withLock {
                    if (ambient) {
                        changed.await(AMBIENT_FRAME_MS, TimeUnit.MILLISECONDS)
                    } else if (animated) {
                        changed.await(40, TimeUnit.MILLISECONDS)
                    } else {
                        dirty = false
                        while (!dirty) changed.await()
                    }
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                logw("led loop", e)
                sleep(1000)
            }
        }
    }

    /**
     * One match-screen step: sample the source screen(s) (not while asleep or while the source
     * screen is off; the lights then keep their last color) and ease toward the result.
     */
    private fun ambientFrame(s: LedState) {
        val ids = ambientDisplays(s.ambient)
        if (awake && ids.isNotEmpty()) {
            frame = (frame + 1) and 0xFFFF
            val d = ids[frame % ids.size]
            val sample = perDisplay.getOrPut(d) { ScreenColor.Acc() }
            sample.clear()
            val ok = screen.sample(d, sample)
            if (!ok) perDisplay.remove(d)
            acc.clear()
            for (id in ids) perDisplay[id]?.let { acc.add(it) }
            if (ok && acc.total > 0) {
                val (r, g, b) = ambientTarget()
                if (ar < 0f) {
                    ar = r
                    ag = g
                    ab = b
                } else {
                    ar += (r - ar) * SMOOTHING
                    ag += (g - ag) * SMOOTHING
                    ab += (b - ab) * SMOOTHING
                }
            }
        }
        if (ar < 0f) {
            // Nothing sampled yet (screen off, capture unavailable): the normal color.
            left.forEach { writeLed(it, s.left, s.brightness) }
            right.forEach { writeLed(it, s.rightColor, s.brightness) }
            return
        }
        val c = (ar.roundToInt().coerceIn(0, 255) shl 16) or (ag.roundToInt().coerceIn(0, 255) shl 8) or ab.roundToInt().coerceIn(0, 255)
        (left + right).forEach { writeLed(it, c, s.brightness) }
    }

    /**
     * Average of the lit pixels with a modest saturation boost (so it isn't grey) and dark scenes
     * lifted a little; a dim neutral when the screen is mostly black.
     */
    private fun ambientTarget(): Triple<Float, Float, Float> {
        if (acc.lit < acc.total * MIN_LIT) return Triple(DIM_NEUTRAL, DIM_NEUTRAL, DIM_NEUTRAL)
        val r = acc.r.toFloat() / acc.lit / 255f
        val g = acc.g.toFloat() / acc.lit / 255f
        val b = acc.b.toFloat() / acc.lit / 255f
        val mx = maxOf(r, g, b)
        if (mx <= 0f) return Triple(DIM_NEUTRAL, DIM_NEUTRAL, DIM_NEUTRAL)
        val sat = (mx - minOf(r, g, b)) / mx
        val k = if (sat > 0f) minOf(1f, sat * SATURATION_BOOST) / sat else 1f
        val scale = (0.45f + 0.55f * mx) / mx * 255f
        fun ch(c: Float) = ((mx - (mx - c) * k).coerceAtLeast(0f) * scale).coerceIn(0f, 255f)
        return Triple(ch(r), ch(g), ch(b))
    }

    /** Fully saturated color for a hue in degrees (pure Kotlin; no native graphics in app_process). */
    private fun hue(deg: Double): Int {
        val h = ((deg % 360.0) + 360.0) % 360.0 / 60.0
        val x = 1.0 - kotlin.math.abs(h % 2.0 - 1.0)
        val (r, g, b) = when (h.toInt()) {
            0 -> Triple(1.0, x, 0.0)
            1 -> Triple(x, 1.0, 0.0)
            2 -> Triple(0.0, 1.0, x)
            3 -> Triple(0.0, x, 1.0)
            4 -> Triple(x, 0.0, 1.0)
            else -> Triple(1.0, 0.0, x)
        }
        return ((r * 255).roundToInt() shl 16) or ((g * 255).roundToInt() shl 8) or (b * 255).roundToInt()
    }

    companion object {
        /** 5 samples a second. Measured on the Thor: about 2 % of a core here, 5 % in SurfaceFlinger. */
        const val AMBIENT_FRAME_MS = 200L

        /** Share of the way to the new color per frame (about half a second to settle). */
        const val SMOOTHING = 0.45f
        const val SATURATION_BOOST = 1.35f

        /** Below this share of lit pixels the screen counts as black. */
        const val MIN_LIT = 0.04f
        const val DIM_NEUTRAL = 40f
    }
}
