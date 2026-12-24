// :app — the APK.

import java.io.File
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    // Reads app/google-services.json and generates the Firebase resource values.
    alias(libs.plugins.google.services)
}

/** True when [name] is an executable on PATH. */
fun hasCommand(name: String): Boolean =
    System
        .getenv("PATH")
        ?.split(File.pathSeparator)
        ?.any { dir -> File(dir, name).canExecute() }
        ?: false

/** The cross-compiler `scripts/build-vyzorix-cli.sh` uses for [abi], or "". */
fun crossCompilerFor(abi: String): String =
    when (abi) {
        "arm64" -> "aarch64-linux-gnu-g++"
        "armeabi-v7a" -> "arm-linux-gnueabihf-g++"
        "x86_64" -> "x86_64-linux-gnu-g++"
        else -> ""
    }

/**
 * The cloud base URL. Empty when unset, which makes the app run bridge-only.
 *
 * Read from a Gradle property first (so a local build can override it), then the
 * environment (so CI can), then empty.
 */
fun cloudBaseUrl(): String =
    (findProperty("cloudBaseUrl") as String?)
        ?: System.getenv("VYZORIX_CLOUD_URL")
        ?: ""

/**
 * SPKI SHA-256 pins for the cloud host, comma separated.
 *
 * Empty disables pinning. A wrong pin is an outage the server cannot fix remotely,
 * so enabling it is a release step with the old and new pins overlapping through a
 * rotation; see doc/TLS_PINNING.md. `VYZORIX_TLS_PINS` lets CI supply it.
 */
fun tlsPins(): String =
    (findProperty("tlsPins") as String?)
        ?: System.getenv("VYZORIX_TLS_PINS")
        ?: ""

/**
 * Whether the exported launcher may rewrite the cloud URL from an intent extra.
 *
 * Off by default: the launcher alias is exported, so any app could otherwise point
 * the agent at a server of its choosing and receive its telemetry. A development
 * build turns it on explicitly.
 */
fun allowCloudUrlOverride(): Boolean =
    (
        (findProperty("allowCloudUrlOverride") as String?)
            ?: System.getenv("VYZORIX_ALLOW_CLOUD_URL_OVERRIDE")
            ?: "false"
    ).toBoolean()

/**
 * The app's version, from the catalog. A Gradle property overrides it so a release
 * build can stamp a version without editing the catalog, which is what the release
 * tooling needs.
 */
fun appVersionCode(): Int =
    (findProperty("appVersionCode") as String?)?.toInt()
        ?: libs.versions.android.appVersionCode
            .get()
            .toInt()

fun appVersionName(): String =
    (findProperty("appVersionName") as String?)
        ?: libs.versions.android.appVersionName
            .get()

/**
 * The pinned server public key material, PEM. Empty when unset.
 *
 * A PEM has newlines, which cannot sit in a Gradle property, so it is supplied
 * with literal `\n` escapes. Those are kept as-is: the value goes into a Java
 * string literal via `buildConfigField`, and `\n` is exactly what a Java string
 * literal needs to become a newline at runtime. Unescaping here would put a real
 * newline into the generated Java source and break the build.
 *
 * **Rotation:** this value may hold more than one PEM block. The connector trusts
 * every block it finds, so a build that carries `[new, old]` keeps working while
 * the server switches to `new`; a later build drops `old`. See PinnedServerKeys.
 */
fun serverPublicKey(): String =
    (findProperty("serverPublicKey") as String?)
        ?: System.getenv("VYZORIX_SERVER_KEY")
        ?: ""

/**
 * The App Check debug token compiled into a debug build.
 *
 * An emulator has no Play Integrity, so a debug build proves App Check with a
 * registered debug token instead. A fixed token (rather than the SDK's random
 * per-install one) is what makes automated verification possible: it is registered
 * once in the project and every debug install can use it.
 */
fun appCheckDebugToken(): String =
    (findProperty("appCheckDebugToken") as String?)
        ?: System.getenv("VYZORIX_APP_CHECK_DEBUG_TOKEN")
        ?: ""

/**
 * Fails a release build that has no cloud configuration.
 *
 * The trust anchor is compiled in and there is no way to add one after the fact, so
 * a release built without it is a device that can never register and can never be
 * fixed in the field — it is sideloaded, with no store to push an update
 * through. Failing here turns that from a silent mis-build into a build error.
 *
 * Scoped to release tasks on purpose: debug builds (and `gate`) still work with no
 * cloud configuration, which is the deliberate bridge-only mode used for tests.
 */
fun requireCloudConfigForRelease() {
    val tasks = gradle.startParameter.taskNames
    val buildingRelease = tasks.any { it.contains("Release", ignoreCase = true) }
    if (!buildingRelease) {
        return
    }

    val missing =
        buildList {
            if (serverPublicKey().isEmpty()) {
                add("serverPublicKey (-PserverPublicKey=... or VYZORIX_SERVER_KEY)")
            }
            if (cloudBaseUrl().isEmpty()) {
                add("cloudBaseUrl (-PcloudBaseUrl=... or VYZORIX_CLOUD_URL)")
            }
        }
    if (missing.isNotEmpty()) {
        throw GradleException(
            "A release build needs a cloud configuration; missing: ${missing.joinToString(
                "; ",
            )}. " +
                "The pinned server key is the device's only trust anchor and is compiled in — " +
                "there is no way to add one to a shipped APK.",
        )
    }
}

requireCloudConfigForRelease()

/** The newest `apksigner` in the SDK this build uses, or null. */
fun apksignerBinary(): File? {
    val roots =
        listOfNotNull(
            runCatching { android.sdkDirectory }.getOrNull(),
            System.getenv("ANDROID_SDK_ROOT")?.let(::File),
            System.getenv("ANDROID_HOME")?.let(::File),
        )

    return roots
        .map { File(it, "build-tools") }
        .filter { it.isDirectory }
        .flatMap { dir -> dir.listFiles().orEmpty().sortedByDescending { it.name } }
        .map { File(it, "apksigner") }
        .firstOrNull { it.isFile && it.canExecute() }
}

/**
 * A signing value from a Gradle property, then the environment, then null.
 *
 * The keystore itself is never in the repo: the release build takes its path and
 * passwords from `-PkeystoreFile=...` or `VYZORIX_KEYSTORE_FILE`, and a build without
 * them simply stays unsigned (which is what `gate` and a debug build want).
 */

fun signingValue(
    property: String,
    env: String,
): String? = (findProperty(property) as String?) ?: System.getenv(env)

/** The release keystore, or null when this build has none. */
fun releaseKeystoreFile(): File? =
    signingValue("keystoreFile", "VYZORIX_KEYSTORE_FILE")
        ?.let { rootProject.file(it) }
        ?.takeIf { it.isFile }

/**
 * The ABI whose rootfs is bundled in the APK.
 *
 * **A universal APK cannot carry per-ABI assets.** Android splits *native libraries*
 * by ABI (`jniLibs/<abi>/`), but `assets/` is shared — there is no `assets/<abi>/`
 * mechanism. So one rootfs goes in the APK and the rest are fetched.
 *
 * `arm64` is the one bundled, because it is the overwhelming majority of Android
 * devices in use. `armeabi-v7a` and `x86_64` are built and published to the release,
 * and a device that is not arm64 downloads its rootfs on first boot. Bundling all
 * three would put ~134 MB of rootfs in every APK for the benefit of a minority.
 *
 * Override with `-ProotfsAbi=...` to build an ABI-specific APK (an app bundle does
 * this properly; a plain universal APK needs this one knob).
 */
fun bundledRootfsAbi(): String =
    (findProperty("rootfsAbi") as String?) ?: System.getenv("VYZORIX_ROOTFS_ABI") ?: "arm64"

/**
 * The bundled rootfs tarball, or null when it has not been built.
 *
 * A missing tarball is not an error: the container is one feature, and a build without
 * it still produces a working app that runs bridge-only until the rootfs is fetched.
 * What is an error is a *present but unverifiable* tarball, which is why the
 * checksum below is read from the same `SHA256SUMS` the release carries.
 */
fun bundledRootfsFile(): File? =
    rootProject
        .file("debian-container/rootfs/dist/debian-core-${bundledRootfsAbi()}.tar.gz")
        .takeIf { it.isFile }

/**
 * The SHA-256 of the core rootfs.
 *
 * The rootfs is not bundled, so this is what the fetcher verifies the download against.
 * It is read from the build's `SHA256SUMS` when present, else from the `rootfsSha256`
 * property / `VYZORIX_ROOTFS_SHA256` env — a release build in a clean checkout (no
 * `dist/`) supplies it that way. An empty value disables the fetch rather than fetching
 * unverified, which is the fail-closed default.
 */
fun bundledRootfsSha256(): String =
    (findProperty("rootfsSha256") as String?)
        ?: System.getenv("VYZORIX_ROOTFS_SHA256")
        ?: sha256FromSums("debian-core-${bundledRootfsAbi()}.tar.gz")

/**
 * The SHA-256 of the **extended** tier, verified after download. Same sources as the
 * core sum: the build's `SHA256SUMS`, else the `rootfsExtendedSha256` property / env.
 */
fun extendedRootfsSha256(): String =
    (findProperty("rootfsExtendedSha256") as String?)
        ?: System.getenv("VYZORIX_ROOTFS_EXTENDED_SHA256")
        ?: sha256FromSums("debian-extended-${bundledRootfsAbi()}.tar.gz")

/** The first field of the SHA256SUMS line for [name], or empty. */
fun sha256FromSums(name: String): String {
    val sums = rootProject.file("debian-container/rootfs/dist/SHA256SUMS")
    if (!sums.isFile) return ""

    return sums
        .readLines()
        .firstOrNull { it.endsWith(name) }
        ?.substringBefore(' ')
        ?.trim()
        .orEmpty()
}

/**
 * The bundled the Vyzorix CLI archive for this build's ABI, or null when it has not been
 * built.
 *
 * Unlike the rootfs, this is always bundled: it is our own code, it is ~360 KB, and
 * a device with no network must still be able to run apps. A missing archive is not
 * an error — the app builds and runs without the supervisor, which is the state a
 * source checkout is in until `scripts/build-vyzorix-cli.sh` has run.
 */
fun bundledVyzorixCliFile(): File? =
    rootProject
        .file("app-runtime/dist/vyzorix-cli-${bundledRootfsAbi()}.tar.gz")
        .takeIf { it.isFile }

/**
 * The SHA-256 of the the Vyzorix CLI archive.
 *
 * the Vyzorix CLI is not bundled, so this is what the fetcher verifies the download against.
 * Computed from the local archive when the build has one (a source checkout that ran
 * `scripts/build-vyzorix-cli.sh`), else supplied via the `vyzorixCliSha256` property /
 * `VYZORIX_CLI_SHA256` env — a release build in a clean checkout has no archive.
 * Empty disables the fetch rather than fetching unverified.
 */
fun vyzorixCliSha256(): String {
    (findProperty("vyzorixCliSha256") as String?)?.let { return it }
    System.getenv("VYZORIX_CLI_SHA256")?.let { return it }

    val file = bundledVyzorixCliFile() ?: return ""

    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }

    return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
}

/**
 * The SHA-256 of an on-demand runtime asset.
 *
 * `runsc-<abi>.tar.gz` and `docker-<abi>.tar.gz` are published beside the rootfs
 * tarballs, so the build's `SHA256SUMS` is the first source; a release build in a
 * clean checkout supplies the value through [property]/[env]. An empty value
 * disables the asset rather than fetching it unverified.
 */
fun runtimeAssetSha256(
    fileName: String,
    property: String,
    env: String,
): String =
    (findProperty(property) as String?)
        ?: System.getenv(env)
        ?: sha256FromSums(fileName)

/**
 * Where a non-arm64 device fetches its rootfs.
 *
 * The GitHub release that carries the tarballs. Kept as a build config so the URL is
 * one place, and so a fork can point at its own release without touching code.
 */
fun rootfsBaseUrl(): String =
    (findProperty("rootfsBaseUrl") as String?)
        ?: System.getenv("VYZORIX_ROOTFS_URL")
        // The PUBLIC assets repo, not this one.
        //
        // This repo is private, and GitHub serves a private repo's release assets only
        // to authenticated callers — so a device in a member of the public's hands
        // gets a 404. The tarballs are Debian packages, public upstream, so they live
        // in their own public repo and the code stays private.
        ?: "https://github.com/VinnsEdesigner/gz-_ASSETS/releases/latest/download"

/**
 * Whether the terminal may run a plain device shell when the container is
 * not installed. Default false: it is a real weakening, since that shell runs as the
 * app's uid. A development build turns it on to exercise the terminal before the
 * Debian rootfs ships.
 */
fun allowUncontainedShell(): Boolean =
    (
        (findProperty("allowUncontainedShell") as String?)
            ?: System.getenv("VYZORIX_ALLOW_UNCONTAINED_SHELL")
            ?: "false"
    ).toBoolean()

android {
    namespace = "com.vyzorix.agent"
    compileSdk =
        libs.versions.android.compileSdk
            .get()
            .toInt()

    defaultConfig {
        applicationId = "com.vyzorix.agent"
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        targetSdk =
            libs.versions.android.targetSdk
                .get()
                .toInt()
        versionCode = appVersionCode()
        versionName = appVersionName()

        // Exposed to code as BuildConfig fields. AGP only generates VERSION_CODE /
        // VERSION_NAME into BuildConfig when a build type overrides them, so the
        // update checker reads these explicit fields instead of relying on that.
        buildConfigField("int", "VERSION_CODE", "${appVersionCode()}")
        buildConfigField("String", "VERSION_NAME", "\"${appVersionName()}\"")

        // Cloud configuration. Both default to empty, which is a valid state: a build
        // with no cloud runs over the bridge alone (see VyzorixApplication). Supply
        // them with -PcloudBaseUrl=... -PserverPublicKey=... or the env vars below.
        //
        // SERVER_PUBLIC_KEY is the pinned server signing key. It is the device's only
        // trust anchor for what the server sends, so it is compiled in rather than
        // fetched — a fetched trust anchor is no anchor at all.
        // Instrumented tests need a runner declared or none are discovered: the task
        // reports "Starting 0 tests" and passes, which looks green while proving
        // nothing.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "CLOUD_BASE_URL", "\"${cloudBaseUrl()}\"")
        // SPKI pins for the cloud host; empty leaves the transport unpinned.
        buildConfigField("String", "TLS_PINS", "\"${tlsPins()}\"")
        // Off unless a development build opts in; the launcher alias is exported.
        buildConfigField("boolean", "ALLOW_CLOUD_URL_OVERRIDE", "${allowCloudUrlOverride()}")
        buildConfigField("String", "SERVER_PUBLIC_KEY", "\"${serverPublicKey()}\"")
        // Registered in the Firebase project's App Check debug tokens. Empty in a
        // build that has none, which falls back to the SDK's logcat-printed token.
        buildConfigField("String", "APP_CHECK_DEBUG_TOKEN", "\"${appCheckDebugToken()}\"")

        // The container's userspace.
        //
        // ROOTFS_SHA256 is what the installer verifies the extracted tree against. It
        // is read from the build's own SHA256SUMS rather than recomputed, so the APK
        // and the published release cannot disagree about what the tarball is. Empty
        // when no rootfs is bundled, which the installer treats as "nothing to verify"
        // — the APK signature already covers a bundled asset.
        buildConfigField("String", "ROOTFS_ABI", "\"${bundledRootfsAbi()}\"")
        buildConfigField("String", "ROOTFS_SHA256", "\"${bundledRootfsSha256()}\"")
        // The extended tier's checksum. It is downloaded, so it is verified after
        // fetching; empty means the tier is unavailable, never unverified.
        buildConfigField("String", "ROOTFS_EXTENDED_SHA256", "\"${extendedRootfsSha256()}\"")
        // Where the device fetches its rootfs. The release that carries the tarballs.
        buildConfigField("String", "ROOTFS_BASE_URL", "\"${rootfsBaseUrl()}\"")
        // the Vyzorix CLI (the supervisor + the terse-command CLI). Fetched from the release,
        // verified against this checksum. Empty means the download path is unavailable,
        // never unverified.
        buildConfigField("String", "VYZORIX_CLI_SHA256", "\"${vyzorixCliSha256()}\"")
        // On-demand runtime assets: gVisor and the docker engine. Fetched when the
        // runtime is switched on, never bundled, so the APK stays small.
        val runscAssetSha =
            runtimeAssetSha256(
                "runsc-${bundledRootfsAbi()}.tar.gz",
                "runscSha256",
                "VYZORIX_RUNSC_SHA256",
            )
        val dockerAssetSha =
            runtimeAssetSha256(
                "docker-${bundledRootfsAbi()}.tar.gz",
                "dockerSha256",
                "VYZORIX_DOCKER_SHA256",
            )
        val adbAssetSha =
            runtimeAssetSha256(
                "adb-${bundledRootfsAbi()}.tar.gz",
                "adbSha256",
                "VYZORIX_ADB_SHA256",
            )
        // The opt-in container tier (Debian + podman + runsc). It is ~330 MB, so it
        // always downloads; an empty sum disables the fetch rather than fetching it
        // unverified. Derived from the build's SHA256SUMS when present.
        val containerTierSha =
            runtimeAssetSha256(
                "debian-container-${bundledRootfsAbi()}.tar.gz",
                "containerTierSha256",
                "VYZORIX_CONTAINER_TIER_SHA256",
            )
        buildConfigField("String", "RUNSC_SHA256", "\"$runscAssetSha\"")
        buildConfigField("String", "DOCKER_SHA256", "\"$dockerAssetSha\"")
        buildConfigField("String", "ADB_SHA256", "\"$adbAssetSha\"")
        buildConfigField("String", "CONTAINER_TIER_SHA256", "\"$containerTierSha\"")
        // Allow the terminal to run a plain device shell when the container is
        // not installed. Off unless asked for, because that shell runs as the app's
        // uid and can read the app's private files, which the container exists to
        // prevent. Set with -PallowUncontainedShell=true or VYZORIX_ALLOW_UNCONTAINED_SHELL.
        buildConfigField("boolean", "ALLOW_UNCONTAINED_SHELL", "${allowUncontainedShell()}")
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        // The rootfs tarball is already gzip -9. Letting AAPT re-compress it costs
        // build time and shrinks nothing, and — the reason this matters — a re-packed
        // asset is no longer the file SHA256SUMS describes, so the installer's check
        // would fail on a perfectly good build. `noCompress` stores it verbatim.
        //
        // `l3` is here for a different reason: `Layer3Installer` marks the install with
        // the archive's **byte length**, read via `AssetManager.openFd`. A *compressed*
        // asset has no fd, so `openFd` throws and the length reads as -1 — a constant
        // that never changes, so a rebuilt Vyzorix CLI never reinstalls on an app update.
        // Storing it uncompressed gives a real fd and a real length. It is itself gzip,
        // so nothing is saved by deflating it again.
        noCompress += listOf("tar.gz", "l3")
    }

    signingConfigs {
        // Created only when a keystore is supplied, so a checkout with no release key
        // still configures and builds (unsigned) instead of failing at configuration.
        releaseKeystoreFile()?.let { store ->
            create("release") {
                storeFile = store
                storePassword = signingValue("keystorePassword", "VYZORIX_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "VYZORIX_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "VYZORIX_KEY_PASSWORD")
            }
        }
    }

    // A release artefact that is not signed cannot be installed over a previous one, so
    // `-PrequireSigning` turns the absence of a key into a configuration failure rather
    // than an unsigned APK that looks like a release. CI passes it; a checkout with no
    // key does not, which is why the default stays permissive.
    if (project.hasProperty("requireSigning") && signingConfigs.findByName("release") == null) {
        throw GradleException(
            "requireSigning was requested but no release keystore was found. Set " +
                "VYZORIX_KEYSTORE_FILE / VYZORIX_KEYSTORE_PASSWORD / VYZORIX_KEY_ALIAS / " +
                "VYZORIX_KEY_PASSWORD (or the matching -P properties). See " +
                "doc/RELEASE_SIGNING.md.",
        )
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            isDebuggable = true
        }
        getByName("release") {
            // Signed when a keystore is supplied (see `signingConfigs` above); an
            // unsigned release is still produced for a checkout without the key, which
            // is what `gate` and local verification use.
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    tasks.register("verifyReleaseSignature") {
        group = "verification"
        // Without this the task can be scheduled before the APK exists and fail for the
        // wrong reason — which is exactly what happened the first time it ran.
        dependsOn("assembleRelease")
        description = "Fails unless the release APK verifies against the release key."

        val apkDir = layout.buildDirectory.dir("outputs/apk/release")
        val configured = signingConfigs.findByName("release") != null

        doLast {
            if (!configured) {
                throw GradleException(
                    "the release build is unsigned: no keystore was supplied (doc/RELEASE_SIGNING.md)",
                )
            }

            val apks =
                apkDir
                    .get()
                    .asFile
                    .listFiles { f -> f.name.endsWith(".apk") }
                    .orEmpty()
            if (apks.isEmpty()) {
                throw GradleException("no release APK was produced")
            }

            // `apksigner` is the authority, and the only check that means anything: a
            // minSdk-26 build is signed with the v2/v3 scheme and carries no
            // META-INF/*.RSA block, so looking for one would call a signed APK unsigned.
            val apksigner =
                apksignerBinary()
                    ?: throw GradleException(
                        "apksigner was not found; set ANDROID_SDK_ROOT so the signature can be checked",
                    )

            for (apk in apks) {
                val process =
                    ProcessBuilder(apksigner.path, "verify", "--print-certs", apk.path)
                        .redirectErrorStream(true)
                        .start()
                val output = process.inputStream.bufferedReader().readText()
                if (process.waitFor() != 0) {
                    throw GradleException("${apk.name} does not verify: $output")
                }

                val signer =
                    output
                        .lineSequence()
                        .firstOrNull { it.contains("certificate DN") }
                        ?.substringAfter("certificate DN: ")
                        .orEmpty()
                logger.lifecycle("signed: ${apk.name} (${apk.length()} bytes, $signer)")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Tests live in the repo-root tests/ tree, matching the other modules.
    //
    // The instrumented source set matters here and nowhere else: `:app` is the only
    // module that has the rootfs asset, so it is the only place the container's
    // terminal can be driven end to end. An `:android-core` instrumented test runs in
    // a different APK with no assets, so `ProotLauncher.isReady()` is false there and
    // the shell falls back to the uncontained one — which is why the container path had
    // no test until now.
    sourceSets {
        getByName("test") {
            java.setSrcDirs(listOf("../tests/app/unit/kotlin"))
        }
        getByName("androidTest") {
            java.setSrcDirs(listOf("../tests/app/instrumented/kotlin"))
        }
    }

    // See android-core: compileSdk is well above minSdk, so an unguarded newer-API
    // call must fail the gate rather than the device.
    lint {
        abortOnError = true
        warningsAsErrors = false
        error += "NewApi"
        disable += "ObsoleteSdkInt"
        disable += "GradleDependency"
        disable += "AndroidGradlePluginVersion"
    }
}

dependencies {
    implementation(project(":android-core"))
    implementation(project(":cloud-connector"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // The push half of the command plane, plus App Check (the attestation the
    // server enforces) and Analytics. Versions come from the BOM.
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    implementation(libs.firebase.analytics)
    implementation(libs.firebase.appcheck.playintegrity)
    // The debug provider is referenced by VyzorixFirebase in src/main, so it must be
    // on the release compile classpath too. It is only installed when BuildConfig.DEBUG
    // is true, so a release build still uses Play Integrity at runtime.
    implementation(libs.firebase.appcheck.debug)
    // The signed token-upload and result-report calls are made from this module.
    implementation(libs.okhttp)

    // The container's end-to-end test lives here because the rootfs asset does. It
    // drives the real service, the real bridge and the real container, so it needs
    // the instrumented runner and nothing to fake with.
    // Robolectric for the shell-selection unit test: `isReady()` is three filesystem
    // checks against an Android context, so the test stages real files rather than
    // mocking. That needs an Android runtime on the JVM.
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.junit4)
    // The OTA live test builds the production UpdateClient, which needs OkHttp. The
    // connector depends on it with `implementation`, so it is not on this classpath
    // transitively; the test names it directly rather than the connector widening its
    // API surface for a test.
    androidTestImplementation(libs.okhttp)
}

/**
 * The rootfs and the Vyzorix CLI are **bundled in the APK**.
 *
 * They are staged as assets below, so a device has its container the moment the APK is
 * installed — no network fetch, no window where the shell is empty because a download
 * failed. The release still publishes the tarballs as separate assets, and the fetch path
 * (with the checksums compiled in above) remains as a fallback, but the bundled copy is
 * the path a device actually uses.
 *
 * The cost is APK size (~60 MB with one rootfs); the benefit is that installing the APK is
 * sufficient. This is a deliberate reversal of the "fetch separately" experiment, which
 * was not stable enough in practice.
 *
 * ## Staging the rootfs
 *
 * `dist/` holds six tarballs; the task copies only the one file the build is configured
 * for, so the APK carries one rootfs. A missing tarball is not an error — the app still
 * builds and runs bridge-only until the rootfs arrives by fetch.
 */
val stageRootfs by tasks.registering {
    val source = bundledRootfsFile()
    val destDir = layout.buildDirectory.dir("generated/rootfsAssets/rootfs")
    val destName = "debian-core.rootfs"

    description = "Stages the ${bundledRootfsAbi()} rootfs into assets/."

    onlyIf { source != null }
    if (source != null) {
        inputs.file(source)
        outputs.file(destDir.map { it.file(destName) })

        doLast {
            // A plain byte copy, NOT Gradle's Copy task, and the `.rootfs` extension is
            // load-bearing: AGP's mergeAssets treats a `.tar.gz` asset as an archive and
            // unpacks it, so the APK would receive an uncompressed tar instead of the gzip
            // SHA256SUMS describes. An extension AGP does not recognise is stored
            // byte-for-byte. The bytes are still gzip; TarGz reads them as such.
            val out = destDir.get().file(destName).asFile
            out.parentFile.mkdirs()
            source.inputStream().use { input -> out.outputStream().use { input.copyTo(it) } }
        }
    }
}

android.sourceSets.getByName("main").assets.srcDir(
    layout.buildDirectory.dir("generated/rootfsAssets"),
)
android.sourceSets.getByName("main").assets.srcDir(
    layout.buildDirectory.dir("generated/vyzorixCliAssets"),
)

/**
 * Builds the the Vyzorix CLI container binaries with their own Makefile.
 *
 * Staging copies whatever is at `app-runtime/dist/`, so the build must produce it first or
 * a source change to the supervisor is invisible on the device. Skipped when the
 * cross-compiler is missing, so a machine without the toolchain still produces an APK.
 */
val buildVyzorixCli by tasks.registering(Exec::class) {
    description = "Cross-compiles the the Vyzorix CLI container binaries for ${bundledRootfsAbi()}."

    val script = rootProject.file("scripts/build-vyzorix-cli.sh")
    // Skipped when the cross-compiler is missing: a checkout that already carries the
    // archive in app-runtime/dist needs no compiler, and staging bundles that archive.
    onlyIf {
        script.isFile && hasCommand(crossCompilerFor(bundledRootfsAbi()))
    }
    if (script.isFile) {
        commandLine("bash", script.absolutePath, "--arch", bundledRootfsAbi())
        inputs.dir(rootProject.file("app-runtime/supervisor/src"))
        inputs.dir(rootProject.file("app-runtime/cli-wrappers"))
        inputs.dir(rootProject.file("native/lib"))
        // `android-bin` is part of the Vyzorix CLI too (it is the container's bridge client), and
        // its command surface lives in `commands.txt`/`apis.txt`. Without this input a
        // change to those files did not invalidate this task, so the archive kept a stale
        // `android-bin` — a new command (`wboot`) was simply absent on the device.
        inputs.dir(rootProject.file("debian-container/android-bin"))
        inputs.file(rootProject.file("app-runtime/supervisor/Makefile"))
        inputs.file(rootProject.file("app-runtime/cli-wrappers/Makefile"))
        inputs.file(script)
        outputs.file(rootProject.file("app-runtime/dist/vyzorix-cli-${bundledRootfsAbi()}.tar.gz"))
    }
}

/**
 * Whether the CLI archive is bundled into the APK.
 *
 * **Off by default.** The CLI is ~35 KB of our own code and it changes on its own
 * cadence, so it ships as a release asset beside the rootfs and is installed by
 * [VyzorixCliInstaller.installFromRelease] — the same path the rootfs uses. Bundling
 * it ties every CLI fix to an APK release, and an APK cannot be pushed to a sideloaded
 * device. A release that wants the archive inside the APK sets `-PbundleVyzorixCli=true`
 * (and must carry its SHA-256, or the download path refuses to fetch unverified).
 */
fun bundleVyzorixCli(): Boolean =
    (
        (findProperty("bundleVyzorixCli") as String?)
            ?: System.getenv("VYZORIX_BUNDLE_CLI")
            ?: "false"
    ).toBoolean()

val stageVyzorixCli by tasks.registering {
    val destDir = layout.buildDirectory.dir("generated/vyzorixCliAssets/vyzorix-cli")
    val destName = "vyzorix-cli.l3"

    description = "Stages the ${bundledRootfsAbi()} the Vyzorix CLI binaries into assets/."

    dependsOn(buildVyzorixCli)

    // Resolved at execution time: the tarball does not exist until `buildVyzorixCli` has run.
    val sourceProvider = providers.provider { bundledVyzorixCliFile() }

    // Runs when there is something to stage OR something staged to remove: gating the
    // task off leaves the previous output in the assets srcDir, and mergeAssets keeps
    // shipping it. That is how an arm64 CLI reached an x86_64 device and the container
    // supervisor died with SIGILL.
    onlyIf {
        bundleVyzorixCli() ||
            destDir
                .get()
                .file(destName)
                .asFile
                .exists()
    }
    if (bundleVyzorixCli()) {
        inputs.file(sourceProvider)
    }
    outputs.file(destDir.map { it.file(destName) })

    doLast {
        val out = destDir.get().file(destName).asFile
        if (!bundleVyzorixCli()) {
            out.delete()

            return@doLast
        }

        val input = sourceProvider.get() ?: return@doLast
        // Same copy-not-srcDir rule and `.l3` extension trick as the rootfs: AGP's
        // mergeAssets unpacks an asset it recognises as an archive. The bytes are gzip.
        out.parentFile.mkdirs()
        input.inputStream().use { from -> out.outputStream().use { from.copyTo(it) } }
    }
}

tasks
    .matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
    .configureEach { dependsOn(stageRootfs, stageVyzorixCli) }

// The lint path reads the same staged directories; Gradle fails a release build for an
// undeclared dependency there, so it needs the same dependency as the merge path.
tasks
    .matching { it.name.contains("Lint") || it.name.contains("lint") }
    .configureEach { dependsOn(stageRootfs, stageVyzorixCli) }
