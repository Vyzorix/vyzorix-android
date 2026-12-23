package com.vyzorix.bridge

/**
 * Who may call the bridge, and what they may call.
 *
 * The platform already refuses to *bind* the service to anyone without the
 * signature-level permission, which is the real gate: it is enforced by the package
 * manager, needs no shared secret, and cannot leak because there is nothing to leak.
 * This policy is the second, narrower gate — it pins the caller's package and limits
 * the API surface, so a mistake in the manifest cannot turn into "any API, anyone".
 *
 * The allowlist is deliberately small and read-mostly. A third-party app that shares
 * the signature is trusted to run code in the same sandbox family, but it is not
 * trusted to drive the terminal, the container, or anything that writes to the device.
 */
internal object BridgePolicy {
    /** Signature-level permission declared by the agent and held only by its siblings. */
    const val PERMISSION = "com.vyzorix.agent.permission.BRIDGE"

    /** The only packages allowed to call, by name as well as by signature. */
    val CALLERS = setOf("com.vyzorix.launchdiag")

    /**
     * The only APIs the bridge will dispatch.
     *
     * `agent_report` is the one write: it exists so a sibling can hand the agent a
     * finding to publish, which is the whole point of the bridge. It is bounded and
     * journalled rather than arbitrary.
     */
    val ALLOWED_APIS =
        setOf(
            "agent_report",
            "diagnose",
            "event_log",
            "fs_meta",
            "installed_apps",
        )

    const val MAX_CALLS_PER_WINDOW = 60
    const val WINDOW_MS = 60_000L

    /** A refusal, or null when the call may proceed. */
    fun refuse(
        callerPackage: String?,
        api: String,
    ): String? =
        when {
            callerPackage.isNullOrEmpty() -> "the caller has no package name"
            callerPackage !in CALLERS -> "$callerPackage is not a permitted bridge caller"
            api !in ALLOWED_APIS -> "$api is not exposed over the bridge"
            else -> null
        }
}

/**
 * A sliding-window counter per caller, so one app cannot flood the bridge.
 *
 * Time is injected so a test can advance it; nothing here sleeps.
 */
internal class BridgeRateLimiter(
    private val now: () -> Long = System::currentTimeMillis,
    private val maxCalls: Int = BridgePolicy.MAX_CALLS_PER_WINDOW,
    private val windowMs: Long = BridgePolicy.WINDOW_MS,
) {
    private val calls = HashMap<String, ArrayDeque<Long>>()

    /** Records one call; false when the caller is over its budget. */
    @Synchronized
    fun allow(callerPackage: String): Boolean {
        val at = now()
        val queue = calls.getOrPut(callerPackage) { ArrayDeque() }

        while (queue.isNotEmpty() && at - queue.first() > windowMs) queue.removeFirst()
        if (queue.size >= maxCalls) return false

        queue.addLast(at)

        return true
    }
}
