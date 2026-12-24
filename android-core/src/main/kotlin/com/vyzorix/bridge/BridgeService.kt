package com.vyzorix.bridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.vyzorix.bridge.apis.AgentDiagnostics
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The bridge a sibling app uses to talk to the agent.
 *
 * ## The security model, in one place
 *
 * Three gates, in order, and each one alone would be enough for a different failure:
 *
 * 1. **The platform**: the service declares `android:permission` with a
 *    `signature`-level permission, so only an app signed with the same certificate
 *    can bind at all. This is enforced by the package manager — there is no token to
 *    steal, no network port to find, and a different signing key simply cannot connect.
 * 2. **The caller's identity**: the package name resolved from the caller's uid must be
 *    in [BridgePolicy.CALLERS]. A sibling that is compromised still has to be that
 *    package.
 * 3. **The API surface**: only the names in [BridgePolicy.ALLOWED_APIS] are dispatched,
 *    through a session token whose allowlist is exactly that set. The router re-checks
 *    it, so even a handler registered later cannot be reached by name.
 *
 * A caller that fails any gate gets `FORBIDDEN` with the reason, and nothing runs.
 *
 * ## The wire
 *
 * A `Messenger`, deliberately: one request, one reply, no AIDL file to keep in sync
 * across two projects. Send `MSG_CALL` with `data` containing `api` (String) and
 * `args` (a nested Bundle of String to String), and set `replyTo`. The reply is
 * `MSG_RESULT` with `ok`, and either `json` or `kind` + `error`.
 */
class BridgeService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("vyzorix-bridge").apply { start() }
        handler = Handler(thread.looper) { message -> onCall(message) }
        messenger = Messenger(handler)

        // Once per process, not once per bind: the probe binds, calls and unbinds, so the
        // platform creates and destroys this service for every call. Recording a start
        // each time would fill the event log with entries that describe nothing.
        if (diagnosticsStarted.compareAndSet(false, true)) {
            AgentDiagnostics.ensureStarted(this)
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        thread.quitSafely()
        super.onDestroy()
    }

    private fun onCall(message: Message): Boolean {
        if (message.what != MSG_CALL) return false

        // Everything below runs on this one thread, and an exception escaping it kills
        // the thread: the service would still answer the binder and never dispatch
        // again. A malformed message from a caller is therefore answered, not fatal.
        val replyTo = message.replyTo
        val api = runCatching { message.data?.getString(KEY_API) }.getOrNull().orEmpty()

        try {
            handle(message, replyTo, api)
        } catch (t: Throwable) {
            Log.w(TAG, "call $api failed: ${t.javaClass.simpleName}", t)
            send(replyTo, refusal(api, "internal: ${t.javaClass.simpleName}"))
        }

        return true
    }

    private fun handle(
        message: Message,
        replyTo: Messenger?,
        api: String,
    ) {
        val args = argsOf(message)
        val caller = callerPackage(message.sendingUid)

        val refusal = BridgePolicy.refuse(caller, api)
        if (refusal != null) {
            Log.w(TAG, "refused $api from ${caller ?: message.sendingUid}: $refusal")
            send(replyTo, refusal(api, refusal))

            return
        }
        // Unreachable while the policy refuses a nameless caller, but stated so a future
        // policy that returns null for one cannot turn into a null check downstream.
        if (caller == null) {
            send(replyTo, refusal(api, "the caller has no package name"))

            return
        }
        if (!limiter.allow(caller)) {
            Log.w(TAG, "refused $api from $caller: over budget")
            send(replyTo, refusal(api, "$caller is over its bridge budget"))

            return
        }

        // No second permission check here: `android:permission` on the service is the
        // gate, and the platform enforced it at bind time. Re-checking from this handler
        // cannot see the caller's identity anyway — `checkCallingPermission` reports on
        // *this* process once the binder transaction is over, which is how the first
        // version of this code refused every legitimate call.

        val token =
            tokenFor("bridge:$caller")
        val outcome =
            runCatching { router.dispatch(this, token, api, args) }
                .getOrElse { ApiOutcome.fail(BridgeErrorKind.INTERNAL, it.javaClass.simpleName) }

        Log.i(TAG, "answered $api ok=${outcome.error == null}")
        send(replyTo, result(api, outcome))
    }

    private fun tokenFor(sessionId: String): SessionToken {
        val current = bridgeToken
        if (current != null && current.isValid) return current

        val issued =
            tokens.issue(
                sessionId = sessionId,
                deviceId = "bridge",
                userId = "external",
                apiAllowlist = BridgePolicy.ALLOWED_APIS,
            )
        bridgeToken = issued
        // The replaced token is still in the registry until it expires; sweeping keeps
        // the map at one entry across a long-lived process.
        tokens.sweep()

        return issued
    }

    /**
     * The caller's package, preferring one the policy names.
     *
     * `getNameForUid` returns the first package of a shared uid, which need not be the
     * one that called. Packages in one uid share a signature — that is what a shared
     * uid means — so the trust boundary is unchanged, but resolving to the permitted
     * name keeps the check about the package the policy was written for.
     */
    private fun callerPackage(uid: Int): String? =
        runCatching {
            val packages = packageManager.getPackagesForUid(uid).orEmpty()
            packages.firstOrNull { it in BridgePolicy.CALLERS } ?: packages.firstOrNull()
        }.getOrNull()

    /**
     * The arguments of one call, as strings.
     *
     * A value that is not a String is dropped rather than cast: `Bundle.getString`
     * throws `ClassCastException` on an Int, which would have killed the bridge thread
     * for a caller that simply sent the wrong type.
     */
    private fun argsOf(message: Message): Map<String, String> {
        val bundle =
            runCatching { message.data?.getBundle(KEY_ARGS) }.getOrNull()
                ?: return emptyMap()

        val out = LinkedHashMap<String, String>(bundle.size())

        for (key in bundle.keySet()) {
            out[key] = runCatching { bundle.getString(key) }.getOrNull().orEmpty()
        }

        return out
    }

    /** Answers a caller that may already be gone; a dead reply must not kill the thread. */
    private fun send(
        replyTo: Messenger?,
        message: Message,
    ) {
        if (replyTo == null) return

        runCatching { replyTo.send(message) }
            .onFailure { Log.w(TAG, "reply dropped: ${it.javaClass.simpleName}") }
    }

    private fun result(
        api: String,
        outcome: ApiOutcome,
    ): Message {
        val data =
            Bundle().apply {
                putString(KEY_API, api)
                putBoolean(KEY_OK, outcome.error == null)
                putString(KEY_JSON, outcome.json)
                putString(KEY_ERROR, outcome.error?.detail)
                putString(KEY_KIND, outcome.error?.kind)
            }

        return Message.obtain(null, MSG_RESULT).apply { this.data = data }
    }

    private fun refusal(
        api: String,
        reason: String,
    ): Message {
        val data =
            Bundle().apply {
                putString(KEY_API, api)
                putBoolean(KEY_OK, false)
                putString(KEY_ERROR, reason)
                putString(KEY_KIND, BridgeErrorKind.FORBIDDEN)
            }

        return Message.obtain(null, MSG_RESULT).apply { this.data = data }
    }

    companion object {
        /**
         * Process-wide, deliberately.
         *
         * The probe's client binds, calls and unbinds, so this service is constructed and
         * destroyed once per call. Per-instance state would give every call a fresh
         * rate-limit budget — making the limiter decorative — and a fresh session token,
         * which is the unbounded map [SessionTokenRegistry] exists to bound. The router is
         * also rebuilt per bind if it lives on the instance, which is a hundred handlers'
         * worth of map for a single call.
         */
        private val router = ApiCatalogue.registerAll(ApiRouter())
        private val tokens = SessionTokenRegistry()
        private val limiter = BridgeRateLimiter()
        private val diagnosticsStarted = AtomicBoolean(false)

        /**
         * The capability the router checks.
         *
         * The allowlist is the static [BridgePolicy.ALLOWED_APIS] and the caller is pinned
         * before the token is used, so a token per call would add nothing.
         */
        @Volatile
        private var bridgeToken: SessionToken? = null

        /** What a client binds: the component name, exported and permission-gated. */
        const val COMPONENT = "com.vyzorix.agent/com.vyzorix.bridge.BridgeService"
        const val PERMISSION = BridgePolicy.PERMISSION

        const val MSG_CALL = 1
        const val MSG_RESULT = 2
        const val KEY_API = "api"
        const val KEY_ARGS = "args"
        const val KEY_OK = "ok"
        const val KEY_JSON = "json"
        const val KEY_ERROR = "error"
        const val KEY_KIND = "kind"

        private const val TAG = "VyzorixBridge"
    }
}
