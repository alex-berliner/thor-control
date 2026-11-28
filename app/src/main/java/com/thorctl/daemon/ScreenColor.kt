package com.thorctl.daemon

import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.IBinder
import java.lang.reflect.Method

/**
 * Average color of what a screen shows, for the "match screen" stick lights. Each sample is one
 * tiny display capture (frame scale 0.02: 38 x 21 for the top screen) made by SurfaceFlinger on
 * the GPU through `IWindowManager.captureDisplay`, then read back (a ~3 KB copy). No screencap
 * process, no full-size frame.
 */
internal class ScreenColor {
    private var ready = false
    private var failed = false
    private lateinit var wm: Any
    private lateinit var capture: Method
    private lateinit var args: Any
    private lateinit var createListener: Method
    private var getBuffer: Method? = null
    private var getHardwareBuffer: Method? = null
    private var pixels = IntArray(0)

    /** Sums of the pixels that aren't near black, and how many pixels were looked at. */
    class Acc {
        var r = 0L
        var g = 0L
        var b = 0L
        var lit = 0
        var total = 0

        fun add(o: Acc) {
            r += o.r
            g += o.g
            b += o.b
            lit += o.lit
            total += o.total
        }

        fun clear() {
            r = 0
            g = 0
            b = 0
            lit = 0
            total = 0
        }
    }

    private fun init(): Boolean {
        if (ready) return true
        if (failed) return false
        try {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "window") as IBinder
            wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
            val sci = Class.forName("android.window.ScreenCaptureInternal")
            createListener = sci.getMethod("createSyncCaptureListener")
            val builderClass = Class.forName("android.window.ScreenCaptureInternal\$CaptureArgs\$Builder")
            val builder = builderClass.getConstructor().newInstance()
            builderClass.getMethod("setFrameScale", Float::class.javaPrimitiveType).invoke(builder, FRAME_SCALE)
            args = builderClass.getMethod("build").invoke(builder)!!
            capture = wm.javaClass.methods.first { it.name == "captureDisplay" && it.parameterCount == 3 }
            ready = true
        } catch (e: Throwable) {
            failed = true
            logw("screen color: display capture unavailable", e)
        }
        return ready
    }

    /** Adds one capture of [displayId] to [acc]; false if the capture failed. */
    fun sample(displayId: Int, acc: Acc): Boolean {
        if (!init()) return false
        var hb: HardwareBuffer? = null
        var hw: Bitmap? = null
        var sw: Bitmap? = null
        try {
            val listener = createListener.invoke(null)!!
            capture.invoke(wm, displayId, args, listener)
            val gb = getBuffer ?: listener.javaClass.getMethod("getBuffer").also { getBuffer = it }
            val shot = gb.invoke(listener) ?: return false
            val ghb = getHardwareBuffer ?: shot.javaClass.getMethod("getHardwareBuffer").also { getHardwareBuffer = it }
            hb = ghb.invoke(shot) as HardwareBuffer
            hw = Bitmap.wrapHardwareBuffer(hb, null) ?: return false
            sw = hw.copy(Bitmap.Config.ARGB_8888, false) ?: return false
            val w = sw.width
            val h = sw.height
            if (pixels.size < w * h) pixels = IntArray(w * h)
            sw.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in 0 until w * h) {
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (maxOf(r, g, b) >= BLACK_LEVEL) {
                    acc.r += r
                    acc.g += g
                    acc.b += b
                    acc.lit++
                }
            }
            acc.total += w * h
            return true
        } catch (e: Throwable) {
            logw("screen color: capture of display $displayId failed", e)
            return false
        } finally {
            sw?.recycle()
            hw?.recycle()
            hb?.close()
        }
    }

    companion object {
        const val FRAME_SCALE = 0.02f

        /** Pixels whose brightest channel is below this count as black and are ignored. */
        const val BLACK_LEVEL = 24
    }
}
