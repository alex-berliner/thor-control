package com.thorctl.daemon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Screenshots for the AYN combos: `screencap` of one screen, or both stacked into one image (top
 * above bottom, each centred on black). Files go to Pictures/Screenshots through the FUSE mount
 * (/storage/emulated), so they get the usual owner and SELinux context, and a media scan puts
 * them in MediaStore: the gallery and other apps see them like any screenshot.
 */
internal class Screenshots(private val displays: DisplayController) {
    enum class Which(val suffix: String) { TOP("top"), BOTTOM("bottom"), BOTH("both") }

    enum class Result { SAVED, SAVED_TOP_ONLY, BOTTOM_OFF, FAILED }

    fun take(which: Which): Result {
        val bottomAvailable = displays.bottomId >= 0 && displays.bottomOn
        if (which == Which.BOTTOM && !bottomAvailable) return Result.BOTTOM_OFF
        val dir = File(DIR)
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var out = File(dir, "Thor_${stamp}_${which.suffix}.png")
        var n = 1
        while (out.exists()) out = File(dir, "Thor_${stamp}_${which.suffix}_${n++}.png")

        val ok = when {
            which == Which.TOP || (which == Which.BOTH && !bottomAvailable) -> capture(displays.topUniqueId, out)
            which == Which.BOTTOM -> capture(displays.bottomUniqueId, out)
            else -> captureBoth(out)
        }
        if (!ok) {
            out.delete()
            logw("screenshot ($which) failed")
            return Result.FAILED
        }
        logi("screenshot saved: $out")
        // MediaProvider indexes most writes through FUSE by itself, but not the daemon's own
        // (the combined image); ask for a scan so every screenshot shows up in the gallery.
        Sys.sh("am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d 'file://${out.path}'", 5000)
        return if (which == Which.BOTH && !bottomAvailable) Result.SAVED_TOP_ONLY else Result.SAVED
    }

    private fun capture(uniqueId: String, file: File): Boolean {
        val phys = uniqueId.substringAfter("local:")
        if (phys.isEmpty()) return false
        Sys.sh("screencap -d $phys -p '${file.path}'", 5000)
        return file.length() > 1000
    }

    private fun captureBoth(out: File): Boolean {
        val tmpTop = File(TMP_DIR, "shot-top.png")
        val tmpBottom = File(TMP_DIR, "shot-bottom.png")
        try {
            File(TMP_DIR).mkdirs()
            if (!capture(displays.topUniqueId, tmpTop) || !capture(displays.bottomUniqueId, tmpBottom)) return false
            val top = BitmapFactory.decodeFile(tmpTop.path) ?: return false
            val bottom = BitmapFactory.decodeFile(tmpBottom.path) ?: return false
            val w = maxOf(top.width, bottom.width)
            val img = Bitmap.createBitmap(w, top.height + bottom.height, Bitmap.Config.ARGB_8888)
            Canvas(img).apply {
                drawColor(Color.BLACK)
                drawBitmap(top, (w - top.width) / 2f, 0f, null)
                drawBitmap(bottom, (w - bottom.width) / 2f, top.height.toFloat(), null)
            }
            FileOutputStream(out).use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
            top.recycle()
            bottom.recycle()
            img.recycle()
            return out.length() > 1000
        } catch (e: Throwable) {
            logw("combining screenshots failed", e)
            return false
        } finally {
            tmpTop.delete()
            tmpBottom.delete()
        }
    }

    companion object {
        const val DIR = "/storage/emulated/0/Pictures/Screenshots"
        const val TMP_DIR = "/data/adb/thorctl"
    }
}
