package com.vyzorix.service

/**
 * The stages of a console-driven asset install, in the order they happen.
 *
 * It lives in `android-core` rather than beside the runner in `cloud-connector` so the
 * notification can render a stage without the lower module depending on the higher one.
 * The runner and the notification therefore name the same enum, and a new stage cannot
 * be added to one without the other.
 */
enum class AssetInstallStage {
    QUEUED,

    /** Asking the device what it already has, before any bytes move. */
    CHECKING,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,

    /** Already installed, healthy, and the same bytes: nothing was downloaded. */
    SKIPPED,
    FAILED,
    PAUSED,
    ;

    /** A failed or paused install can be started again without a new request. */
    val resumable: Boolean
        get() = this == FAILED || this == PAUSED
}
