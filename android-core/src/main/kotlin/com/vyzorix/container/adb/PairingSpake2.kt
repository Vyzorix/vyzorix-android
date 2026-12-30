package com.vyzorix.container.adb

/**
 * SPAKE2 for adb's wireless-debugging pairing, from the BoringSSL vendored in `third_party`.
 *
 * <p>The platform has the symbols but will not let an app load them — `/system/etc/public.libraries.txt`
 * does not list `libcrypto.so`, measured on an emulator — so the algorithm travels with the app.
 * The identities and the password construction are AOSP's, which is what makes the exchange
 * interoperable with the adbd on the other end.
 */
object PairingSpake2 {
    init {
        runCatching { System.loadLibrary("vyzorix_core") }
    }

    /** True when the shim loaded and the vendored crypto is present. */
    fun available(): Boolean = runCatching { nativeAvailable() }.getOrDefault(false)

    /** What the shim is, for a log or a test that has to explain itself. */
    fun diagnostics(): String = runCatching { nativeDiagnostics() }.getOrDefault("shim not loaded")

    /** One exchange: our message, then the derived key once theirs arrives. */
    class Session internal constructor(private val handle: Long) {
        fun message(): ByteArray = nativeMsg(handle) ?: ByteArray(0)

        fun process(theirMessage: ByteArray): Boolean = nativeProcess(handle, theirMessage)

        /** AES-256-CTR with the derived key — the same call decrypts. */
        fun cipher(input: ByteArray): ByteArray? = nativeCipher(handle, input)

        fun close() {
            if (handle != 0L) {
                runCatching { nativeFree(handle) }
            }
        }
    }

    fun client(password: ByteArray): Session? = session(password, true)

    /**
     * Either role. The server role exists so the exchange can be exercised against itself in a
     * test — the property that matters is that two parties with the same password agree and two
     * with different ones do not, and that must be checkable without a phone showing a code.
     */
    fun session(password: ByteArray, isClient: Boolean): Session? {
        if (!available()) {
            return null
        }
        val handle = runCatching { nativeCreate(isClient, password) }.getOrDefault(0L)

        return if (handle == 0L) null else Session(handle)
    }

    private external fun nativeAvailable(): Boolean

    private external fun nativeDiagnostics(): String

    private external fun nativeCreate(isClient: Boolean, password: ByteArray): Long

    private external fun nativeMsg(handle: Long): ByteArray?

    private external fun nativeProcess(handle: Long, theirMessage: ByteArray): Boolean

    private external fun nativeCipher(handle: Long, input: ByteArray): ByteArray?

    private external fun nativeFree(handle: Long)
}
