package com.thorctl.daemon

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.lang.reflect.Method

/**
 * Volume per screen: each screen has its own level, applied to the apps visible there (an app on
 * both screens gets the top level, apps on neither are left at full volume). It works on players,
 * not streams, so the media volume (the volume keys) stays one for both screens and these levels
 * scale below it.
 *
 * Every Java player (AudioTrack, MediaPlayer, SoundPool, ExoPlayer), every OpenSL ES player and
 * every AAudio stream registers with AudioService and exposes an IPlayer; as root we get their
 * PlayerProxy from the active playback configurations and call setVolume(). The players multiply
 * it with the app's own volume (PlayerBase / TrackPlayerBase / AAudio's duck-and-mute volume), so
 * apps keep control of theirs. AudioService tells us when players come and go; app moves are
 * picked up by the daemon's housekeeping tick.
 */
internal class ScreenVolume(private val displays: DisplayController, private val onPlayersChanged: () -> Unit) {
    /** Slider positions, 0..1; 1 = full (the media volume). */
    @Volatile
    var top = 1f

    @Volatile
    var bottom = 1f

    private var service: Any? = null
    private var registered = false
    private val methods = HashMap<String, Method>()

    /** Gain we last set, per player (piid); players we never touched are at 1. */
    private val applied = HashMap<Int, Float>()
    private val uidOf = HashMap<String, Int>()

    /** Set every app player once (after a daemon restart a player may still carry an old level). */
    private var force = true

    /** Called by AudioService (oneway) whenever a player appears, changes state or goes away. */
    private val dispatcher = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == FIRST_CALL_TRANSACTION) {
                onPlayersChanged()
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun call(obj: Any, name: String, vararg args: Any?): Any? {
        val m = methods.getOrPut(obj.javaClass.name + "." + name) {
            obj.javaClass.methods.first { it.name == name && it.parameterCount == args.size }
        }
        return m.invoke(obj, *args)
    }

    private fun service(): Any? {
        service?.let { if ((call(it, "asBinder") as IBinder).isBinderAlive) return it }
        registered = false
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio") as? IBinder
            ?: return null
        service = Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)
        return service
    }

    private fun register(svc: Any) {
        if (registered) return
        val iface = Class.forName("android.media.IPlaybackConfigDispatcher\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, dispatcher)
        call(svc, "registerPlaybackCallback", iface)
        registered = true
    }

    /** Perceived loudness is closer to the square of the gain than to the gain itself. */
    private fun gain(level: Float): Float = level.coerceIn(0f, 1f).let { it * it }

    private fun uidsOn(displayId: Int): Set<Int> {
        if (displayId < 0) return emptySet()
        return SystemServices.visiblePackages(displayId).mapNotNullTo(HashSet()) { pkg ->
            uidOf[pkg] ?: SystemServices.appUid(pkg)?.also { uidOf[pkg] = it }
        }
    }

    /** Brings every app player to its screen's level. Cheap no-op while both levels are full. */
    @Synchronized
    fun apply() {
        if (!force && top >= 1f && bottom >= 1f && applied.values.all { it == 1f }) {
            applied.clear()
            return
        }
        val svc = service() ?: return
        register(svc)
        val configs = call(svc, "getActivePlaybackConfigurations") as? List<*> ?: return
        val topUids = uidsOn(displays.topId)
        val bottomUids = uidsOn(displays.bottomId)
        val seen = HashSet<Int>()
        for (c in configs) {
            if (c == null) continue
            val uid = call(c, "getClientUid") as Int
            if (uid < FIRST_APP_UID) continue
            val piid = call(c, "getPlayerInterfaceId") as Int
            seen += piid
            val g = when (uid) {
                in topUids -> gain(top)
                in bottomUids -> gain(bottom)
                else -> 1f
            }
            if (!force && (applied[piid] ?: 1f) == g) continue
            val proxy = call(c, "getPlayerProxy") ?: continue
            try {
                call(proxy, "setVolume", g)
                applied[piid] = g
            } catch (e: Throwable) {
                logw("screen volume: player $piid (uid $uid) refused", e)
            }
        }
        applied.keys.retainAll(seen)
        force = false
    }

    /** Every player we changed back to full volume (daemon exit, module disabled). */
    @Synchronized
    fun restoreAll() {
        if (applied.values.all { it == 1f }) return
        try {
            val svc = service() ?: return
            val configs = call(svc, "getActivePlaybackConfigurations") as? List<*> ?: return
            for (c in configs) {
                if (c == null) continue
                val piid = call(c, "getPlayerInterfaceId") as Int
                if ((applied[piid] ?: 1f) == 1f) continue
                call(c, "getPlayerProxy")?.let { call(it, "setVolume", 1f) }
            }
            applied.clear()
            logi("screen volume: players back to full volume")
        } catch (e: Throwable) {
            logw("screen volume: restore failed", e)
        }
    }

    companion object {
        const val FIRST_APP_UID = 10000
    }
}
