package org.videolan.vlc.media

import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/**
 * Logs when the system freezes and unfreezes the process that hosts a binder, with `IBinder.addFrozenStateChangeCallback`.
 *
 * That API is from Android 16 (API 36) and it reports the frozen state of the process on the other side of a
 * binder that was received from another process (a bound service of another process, for instance). It does not
 * exist before Android 16, and a binder of the own process refuses it with an [UnsupportedOperationException]:
 * an app is not told that its own process is frozen. It is called by reflection, so that nothing depends on it at
 * build time, and every failure is caught: it only ever logs, under [FreezeGuard.TAG].
 */
object FrozenStateWatcher {
    private const val TAG = FreezeGuard.TAG
    private const val CALLBACK_CLASS = "android.os.IBinder\$FrozenStateChangeCallback"

    private val watched = HashMap<IBinder, Any>()

    /**
     * Starts to log the frozen state of the process that hosts [binder].
     *
     * @param label what the binder is, for the log
     * @param onChange called on the main thread with true when the process is frozen, false when it runs again
     * @return true when the system accepted the callback
     */
    fun watch(binder: IBinder?, label: String, onChange: ((frozen: Boolean) -> Unit)? = null): Boolean {
        if (binder == null) return false
        if (Build.VERSION.SDK_INT < 36) {
            Log.i(TAG, "The frozen state of other processes is only reported from Android 16: $label is not watched")
            return false
        }
        synchronized(watched) { if (watched.containsKey(binder)) return true }
        return try {
            val callbackClass = Class.forName(CALLBACK_CLASS)
            val frozenState = try {
                callbackClass.getField("STATE_FROZEN").getInt(null)
            } catch (e: Exception) {
                0
            }
            val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { proxy, method, args ->
                when (method.name) {
                    "onFrozenStateChanged" -> {
                        val frozen = (args?.getOrNull(1) as? Int) == frozenState
                        Log.i(TAG, "The process of $label is ${if (frozen) "frozen" else "running again"}")
                        onChange?.invoke(frozen)
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    "toString" -> "FrozenStateWatcher($label)"
                    else -> null
                }
            }
            val handler = Handler(Looper.getMainLooper())
            IBinder::class.java.getMethod("addFrozenStateChangeCallback", Executor::class.java, callbackClass)
                    .invoke(binder, Executor { handler.post(it) }, callback)
            synchronized(watched) { watched[binder] = callback }
            Log.i(TAG, "Watching the frozen state of the process of $label")
            true
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is UnsupportedOperationException) {
                Log.i(TAG, "$label does not report a frozen state (its binder is not from another process)")
            } else {
                Log.w(TAG, "The frozen state of $label cannot be watched", cause)
            }
            false
        } catch (e: Throwable) {
            Log.w(TAG, "The frozen state of $label cannot be watched: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Stops what [watch] started for [binder]. */
    fun unwatch(binder: IBinder?) {
        if (binder == null) return
        val callback = synchronized(watched) { watched.remove(binder) } ?: return
        try {
            val callbackClass = Class.forName(CALLBACK_CLASS)
            IBinder::class.java.getMethod("removeFrozenStateChangeCallback", callbackClass).invoke(binder, callback)
        } catch (e: Throwable) {
            Log.i(TAG, "The frozen state callback could not be removed: ${e.javaClass.simpleName}")
        }
    }
}
