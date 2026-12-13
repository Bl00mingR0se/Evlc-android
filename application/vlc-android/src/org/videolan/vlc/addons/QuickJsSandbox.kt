package org.videolan.vlc.addons

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

private const val TAG = "VLC/AddonSandbox"

/**
 * Runs the script of one add-on in its own QuickJS engine and connects it to the app through the few functions of the
 * evlc object. This is the whole sandbox:
 *  - The engine has no file, process, timer or network functions of its own. The only ways out are the natives defined here, and
 *    each of them checks the manifest (permissions, hosts), the rate and the size of what it is given before it does anything.
 *  - It runs on a thread of its own at a low priority, with a limit of [MEMORY_LIMIT] bytes of memory and [STACK_LIMIT] bytes of
 *    stack, and every call into the script has a time limit. When the time limit passes the add-on is cut off: it gets no more
 *    calls and no more answers, and the screen is told. Known limit of the library version in use (no way to interrupt a
 *    running script): a script stuck in an endless loop cannot be stopped inside the app, so its thread is left behind at the
 *    lowest priority until the app is closed.
 *  - The add-on only runs while its screen is open: [stop] ends it.
 * All callbacks of [Listener] arrive on the main thread.
 */
class QuickJsSandbox(
        private val addon: InstalledAddon,
        private val listener: Listener,
) {
    interface Listener {
        /** The add-on drew a new screen (already checked) */
        fun onRender(root: UiNode)

        fun onToast(text: String)

        fun onLog(line: String)

        /** The add-on asks to play [url]; only sent when the manifest has the player permission */
        fun onPlay(url: String)

        /** A script error or a refused call that the user should see */
        fun onError(message: String)

        /** True while a call into the script is running */
        fun onBusy(busy: Boolean)

        /** The add-on was cut off or could not start; it will not run again until its screen is opened again */
        fun onStopped(reason: String)
    }

    private class Outcome(val error: String?)

    private val manifest = addon.manifest
    private val storage = AddonManager.storageOf(addon)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var stopped = false

    @Volatile
    private var engine: QuickJs? = null

    @Volatile
    private var lastJob: Deferred<Outcome>? = null

    @Volatile
    private var workerTid = 0

    private val queued = AtomicInteger(0)
    private val httpInFlight = AtomicInteger(0)
    private val httpLimit = AddonRateLimit(30, 60_000L)
    private val renderLimit = AddonRateLimit(30, 1_000L)
    private val toastLimit = AddonRateLimit(5, 10_000L)
    private val playLimit = AddonRateLimit(5, 10_000L)
    private val logLimit = AddonRateLimit(100, 1_000L)
    private val callLock = Mutex()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
        Log.w(TAG, "Unhandled error around the add-on ${manifest.id}", error)
    })

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        val thread = Thread(null, Runnable {
            workerTid = Process.myTid()
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "evlc-addon-" + manifest.id, THREAD_STACK)
        thread.isDaemon = true
        thread
    }

    private val dispatcher = executor.asCoroutineDispatcher()

    /** Loads the script and calls its onStart(); everything after that goes through [dispatch] */
    fun start() {
        scope.launch {
            callLock.withLock { runStart() }
        }
    }

    /**
     * Calls onAction(id, payload) of the script: [actionId] is the id of the button, list entry or switch that was used and
     * [payloadJson] the JSON text of what goes with it ({"inputs": {...}} and for a switch also "checked"). Calls are handled
     * one after the other; when too many are waiting the new one is dropped.
     */
    fun dispatch(actionId: String, payloadJson: String) {
        if (stopped) return
        if (!AddonUiTree.isValidId(actionId) || payloadJson.length > MAX_PAYLOAD_CHARS) return
        if (queued.incrementAndGet() > MAX_QUEUED) {
            queued.decrementAndGet()
            post { listener.onToast("The add-on is still busy") }
            return
        }
        scope.launch {
            try {
                callLock.withLock { runAction(actionId, payloadJson) }
            } finally {
                queued.decrementAndGet()
            }
        }
    }

    /** The screen of the add-on was closed: no more calls, the engine is released as soon as the script is idle */
    fun stop() {
        if (stopped) return
        stopped = true
        release()
    }

    // ---- running the script -------------------------------------------------------------------------------------------

    private suspend fun runStart() {
        if (stopped) return
        post { listener.onBusy(true) }
        val outcome = guarded(START_TIMEOUT_MS) { startUp() }
        post { listener.onBusy(false) }
        if (outcome == null) {
            abandon("The add-on did not start in time and was cut off.")
            return
        }
        val error = outcome.error
        if (error != null) abandon("The add-on could not start: $error")
    }

    private suspend fun runAction(actionId: String, payloadJson: String) {
        val js = engine
        if (stopped || js == null) return
        post { listener.onBusy(true) }
        val code = "__evlc_dispatch(\"action\"," + JSONObject.quote(actionId) + "," + JSONObject.quote(payloadJson) + ");void 0;"
        val outcome = guarded(CALL_TIMEOUT_MS) {
            runScript(js, code, "evlc-action.js")
            null
        }
        post { listener.onBusy(false) }
        if (outcome == null) {
            abandon("The add-on took too long to answer and was cut off.")
            return
        }
        val error = outcome.error
        if (error != null) post { listener.onError(error) }
    }

    /** Runs on the thread of the add-on: makes the engine, gives it the natives and the prelude, then runs the script and onStart() */
    private suspend fun startUp(): String? {
        val source = AddonManager.readScript(addon) ?: return "the script " + manifest.main + " could not be read"
        val js = QuickJs.create(dispatcher)
        engine = js
        js.memoryLimit = MEMORY_LIMIT
        js.maxStackSize = STACK_LIMIT
        defineNatives(js)
        runScript(js, PRELUDE, "evlc-prelude.js")
        runScript(js, source + "\n;void 0;\n", manifest.main)
        runScript(js, "__evlc_dispatch(\"start\",\"\",\"\");void 0;", "evlc-start.js")
        return null
    }

    /** Runs one script in the engine, as a script (not a module), and returns when it and everything that it started has finished */
    private suspend fun runScript(js: QuickJs, code: String, filename: String) {
        suspendCoroutineUninterceptedOrReturn<Any?> { continuation -> QuickJsBridge.evaluate(js, code, filename, false, continuation) }
    }

    /**
     * Runs [body] on the thread of the add-on and waits at most [timeoutMs] for it. The result is null when the time ran out
     * (the body keeps running on its thread, there is no way to stop native code from here), otherwise it holds the error text
     * of the body, if there was one.
     */
    private suspend fun guarded(timeoutMs: Long, body: suspend () -> String?): Outcome? {
        val job = scope.async(dispatcher) {
            try {
                Outcome(body())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome(describe(e))
            } catch (e: LinkageError) {
                Outcome("the script engine could not be loaded (" + e.javaClass.simpleName + ")")
            }
        }
        lastJob = job
        val outcome = withTimeoutOrNull(timeoutMs) { job.await() }
        if (outcome == null) job.cancel()
        return outcome
    }

    private fun describe(e: Exception): String = (e.message ?: e.javaClass.simpleName).take(MAX_ERROR_CHARS)

    /** The add-on is cut off: it gets no more calls, its thread is set to the lowest priority and the screen is told */
    private fun abandon(reason: String) {
        if (stopped) return
        stopped = true
        val tid = workerTid
        if (tid != 0) {
            try {
                Process.setThreadPriority(tid, Process.THREAD_PRIORITY_LOWEST)
            } catch (e: Exception) {
                Log.w(TAG, "Could not lower the priority of the add-on thread", e)
            }
        }
        main.post { listener.onStopped(reason) }
        release()
    }

    /** Waits for the script to be idle (for ever when it is stuck), then closes the engine and the thread */
    private fun release() {
        scope.launch(Dispatchers.IO) {
            val pending = lastJob
            if (pending != null) {
                pending.cancel()
                pending.join()
            }
            val js = engine
            engine = null
            if (js != null) {
                try {
                    withContext(dispatcher) { js.close() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Could not close the engine of ${manifest.id}", e)
                }
            }
            executor.shutdown()
            scope.cancel()
        }
    }

    private fun post(block: () -> Unit) {
        main.post {
            if (!stopped) block()
        }
    }

    // ---- what the script can call --------------------------------------------------------------------------------------

    private fun arg(args: Array<out Any?>, index: Int): String = (args.getOrNull(index) as? String).orEmpty()

    private fun okJson() = "{\"ok\":true}"

    private fun errorJson(message: String): String = JSONObject().put("ok", false).put("error", message).toString()

    private inline fun safe(block: () -> String): String = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "A call of the add-on ${manifest.id} failed", e)
        errorJson("internal error (" + e.javaClass.simpleName + ")")
    }

    private fun defineNatives(js: QuickJs) {
        QuickJsBridge.define(js, "__evlc_meta", QuickJsBridge.Native { _ ->
            safe { metaCall() }
        })
        QuickJsBridge.define(js, "__evlc_log", QuickJsBridge.Native { args ->
            safe { logCall(arg(args, 0)) }
        })
        QuickJsBridge.define(js, "__evlc_error", QuickJsBridge.Native { args ->
            safe { errorCall(arg(args, 0)) }
        })
        QuickJsBridge.define(js, "__evlc_store", QuickJsBridge.Native { args ->
            safe { storeCall(arg(args, 0), arg(args, 1), arg(args, 2)) }
        })
        QuickJsBridge.define(js, "__evlc_ui", QuickJsBridge.Native { args ->
            safe { uiCall(arg(args, 0)) }
        })
        QuickJsBridge.define(js, "__evlc_toast", QuickJsBridge.Native { args ->
            safe { toastCall(arg(args, 0)) }
        })
        QuickJsBridge.define(js, "__evlc_play", QuickJsBridge.Native { args ->
            safe { playCall(arg(args, 0)) }
        })
        QuickJsBridge.defineAsync(js, "__evlc_http", QuickJsBridge.AsyncNative { args, continuation ->
            // the library hands over the continuation of the promise of the script; the answer goes to it when the request is done
            @Suppress("UNCHECKED_CAST")
            val completion = continuation as Continuation<String>
            val request: suspend () -> String = { httpCall(arg(args, 0), arg(args, 1)) }
            request.startCoroutineUninterceptedOrReturn(completion)
        })
    }

    private fun metaCall(): String = JSONObject()
            .put("apiLevel", AddonRules.API_LEVEL)
            .put("id", manifest.id)
            .put("version", manifest.version)
            .toString()

    private fun logCall(text: String): String {
        if (logLimit.allow(System.currentTimeMillis())) {
            val line = AddonUiTree.clean(text, MAX_LOG_CHARS)
            Log.i(TAG, manifest.id + ": " + line)
            post { listener.onLog(line) }
        }
        return okJson()
    }

    private fun errorCall(text: String): String {
        val message = AddonUiTree.clean(text, MAX_ERROR_CHARS)
        Log.w(TAG, manifest.id + " reported: " + message)
        post { listener.onError(message) }
        return okJson()
    }

    private fun storeCall(op: String, key: String, value: String): String = when (op) {
        "get" -> JSONObject().put("ok", true).put("value", storage.get(key) ?: JSONObject.NULL).toString()
        "set" -> if (storage.set(key, value)) okJson() else errorJson("the value could not be stored (key: up to 64 letters, digits and . _ : -; value: up to 16 KB; up to 200 keys)")
        "remove" -> {
            storage.remove(key)
            okJson()
        }
        else -> errorJson("unknown storage action")
    }

    private fun uiCall(json: String): String {
        if (!renderLimit.allow(System.currentTimeMillis())) return errorJson("too many screen updates (30 a second at most)")
        return when (val parsed = AddonUiTree.parse(json)) {
            is UiResult.Ok -> {
                val root = parsed.root
                post { listener.onRender(root) }
                okJson()
            }
            is UiResult.Invalid -> errorJson(parsed.reason)
        }
    }

    private fun toastCall(text: String): String {
        if (!toastLimit.allow(System.currentTimeMillis())) return errorJson("too many messages (5 in 10 seconds at most)")
        val message = AddonUiTree.clean(text, MAX_TOAST_CHARS)
        post { listener.onToast(message) }
        return okJson()
    }

    private fun playCall(url: String): String {
        if (AddonPermission.PLAYER !in manifest.permissions) return errorJson("this add-on did not ask for the player permission")
        if (!playLimit.allow(System.currentTimeMillis())) return errorJson("too many play requests (5 in 10 seconds at most)")
        val checked = AddonHttp.checkPlayUrl(url) ?: return errorJson("only http, https and rtsp addresses can be played")
        post { listener.onPlay(checked) }
        return okJson()
    }

    private suspend fun httpCall(url: String, headersJson: String): String {
        if (AddonPermission.NETWORK !in manifest.permissions) return errorJson("this add-on did not ask for the network permission")
        if (!httpLimit.allow(System.currentTimeMillis())) return errorJson("too many requests (30 a minute at most)")
        if (httpInFlight.incrementAndGet() > MAX_HTTP_IN_FLIGHT) {
            httpInFlight.decrementAndGet()
            return errorJson("too many requests at the same time (3 at most)")
        }
        try {
            val headers = readHeaders(headersJson)
            val response = withContext(Dispatchers.IO) { AddonHttp.get(url, manifest.hosts, headers, USER_AGENT) }
            return JSONObject()
                    .put("status", response.status)
                    .put("body", response.body)
                    .put("truncated", response.truncated)
                    .put("url", response.url)
                    .toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AddonHttpDenied) {
            return errorJson(e.message ?: "refused")
        } catch (e: IOException) {
            return errorJson("network problem (" + e.javaClass.simpleName + ")")
        } catch (e: Exception) {
            Log.w(TAG, "A request of the add-on ${manifest.id} failed", e)
            return errorJson("the request failed (" + e.javaClass.simpleName + ")")
        } finally {
            httpInFlight.decrementAndGet()
        }
    }

    private fun readHeaders(json: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext() && out.size < MAX_HEADER_KEYS) {
                val key = keys.next()
                val value = obj.opt(key)
                if (value is String) out[key] = value
            }
        } catch (e: JSONException) {
            // no usable headers: the request goes out without them
        }
        return out
    }

    companion object {
        private const val MEMORY_LIMIT = 32L * 1024 * 1024
        private const val STACK_LIMIT = 256L * 1024
        private const val THREAD_STACK = 2L * 1024 * 1024
        private const val START_TIMEOUT_MS = 30_000L
        private const val CALL_TIMEOUT_MS = 30_000L
        private const val MAX_QUEUED = 8
        private const val MAX_PAYLOAD_CHARS = 64 * 1024
        private const val MAX_HTTP_IN_FLIGHT = 3
        private const val MAX_HEADER_KEYS = 32
        private const val MAX_LOG_CHARS = 500
        private const val MAX_ERROR_CHARS = 500
        private const val MAX_TOAST_CHARS = 200
        private const val USER_AGENT = "EVLC-Addon/1"

        /**
         * The JavaScript that runs before the script of the add-on. It picks the natives up, takes them off the global object and
         * builds the frozen evlc object (and a console that writes to the log) from them. The script of the add-on only ever sees
         * evlc and console. Written without dollar signs, so Kotlin does not try to read parts of it as templates.
         */
        private const val PRELUDE = """
(function (g) {
  "use strict";
  function take(name) {
    var v = g[name];
    try { delete g[name]; } catch (e) { }
    if (g[name] !== undefined) { try { g[name] = undefined; } catch (e2) { } }
    return v;
  }
  var nMeta = take("__evlc_meta"), nLog = take("__evlc_log"), nError = take("__evlc_error"), nStore = take("__evlc_store"),
      nUi = take("__evlc_ui"), nToast = take("__evlc_toast"), nPlay = take("__evlc_play"), nHttp = take("__evlc_http");
  var meta = JSON.parse(nMeta());
  function show(v) {
    if (typeof v === "string") return v;
    try { var s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); }
  }
  function log() {
    var parts = [];
    for (var i = 0; i < arguments.length; i++) parts.push(show(arguments[i]));
    nLog(parts.join(" "));
  }
  function check(raw) {
    var r = JSON.parse(raw);
    if (!r.ok) throw new Error(r.error || "failed");
    return r;
  }
  function fail(e) {
    nError(String(e && e.message ? e.message : e));
  }
  var evlc = Object.freeze({
    apiLevel: meta.apiLevel,
    addon: Object.freeze({ id: meta.id, version: meta.version }),
    log: log,
    storage: Object.freeze({
      get: function (key) { return check(nStore("get", String(key), "")).value; },
      set: function (key, value) { check(nStore("set", String(key), String(value))); },
      remove: function (key) { check(nStore("remove", String(key), "")); }
    }),
    ui: Object.freeze({
      render: function (tree) {
        var json = JSON.stringify(tree);
        if (typeof json !== "string") throw new Error("the screen cannot be written as JSON");
        check(nUi(json));
      },
      toast: function (text) { check(nToast(String(text))); }
    }),
    http: Object.freeze({
      get: async function (url, options) {
        var headers = {};
        if (options && options.headers && typeof options.headers === "object") {
          var names = Object.keys(options.headers);
          for (var i = 0; i < names.length && i < 16; i++) headers[names[i]] = String(options.headers[names[i]]);
        }
        var r = JSON.parse(await nHttp(String(url), JSON.stringify(headers)));
        if (r.ok === false) throw new Error(r.error || "the request failed");
        return Object.freeze({ status: r.status, ok: r.status >= 200 && r.status < 300, body: r.body, truncated: r.truncated, url: r.url });
      }
    }),
    player: Object.freeze({
      play: function (url) { check(nPlay(String(url))); }
    })
  });
  Object.defineProperty(g, "evlc", { value: evlc, writable: false, configurable: false, enumerable: false });
  Object.defineProperty(g, "console", {
    value: Object.freeze({ log: log, info: log, warn: log, error: log, debug: log }),
    writable: false, configurable: false, enumerable: false
  });
  Object.defineProperty(g, "__evlc_dispatch", {
    value: function (kind, id, payload) {
      var fn = null;
      if (kind === "start") { if (typeof onStart === "function") fn = onStart; }
      else if (typeof onAction === "function") fn = onAction;
      if (fn === null) return;
      var result;
      try {
        result = (kind === "start") ? fn() : fn(id, payload ? JSON.parse(payload) : {});
      } catch (e) { fail(e); return; }
      if (result && typeof result.then === "function") result.then(undefined, fail);
    },
    writable: false, configurable: false, enumerable: false
  });
})(globalThis);
"""
    }
}
