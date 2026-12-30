// :android-core

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    buildFeatures {
        // IUsbOwner: the USB owner process contract.
        aidl = true
    }

    namespace = "com.vyzorix"
    compileSdk =
        libs.versions.android.compileSdk
            .get()
            .toInt()
    ndkVersion = "26.3.11579264"

    defaultConfig {
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                // The capability layer is PTY and USB work; arm64 covers current
                // target, armeabi-v7a covers older handsets, x86_64 keeps
                // emulator builds working for CI.
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
                cppFlags +=
                    listOf(
                        "-std=c++17",
                        "-Wall",
                        "-Werror",
                        "-Wno-unused-parameter",
                        "-fvisibility=hidden",
                    )
                arguments += listOf("-DANDROID_STL=c++_static")
                // clang-tidy needs a compile database; AGP does not emit one by
                // default, so the gate asks for it explicitly.
                if (project.findProperty("exportCompileCommands") == "true") {
                    arguments += listOf("-DCMAKE_EXPORT_COMPILE_COMMANDS=ON")
                }
            }
        }

        consumerProguardFiles("consumer-rules.pro")
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-O0", "-g", "-DVYZORIX_DEBUG=1")
                }
            }
        }
        release {
            isMinifyEnabled = false
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-O2", "-DVYZORIX_DEBUG=0")
                }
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

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
        }
    }

    // Lint is part of the gate because compileSdk (34) is deliberately far above
    // minSdk (26): an unguarded call to a newer API compiles cleanly and throws
    // NoSuchMethodError on the target device. `NewApi` is the check that catches
    // exactly that, and it is an error here rather than a warning.
    lint {
        abortOnError = true
        warningsAsErrors = false
        error += "NewApi"
        // Version-conditional code is the point of a compat package; the check
        // that flags "this could be unconditional" is noise for that pattern.
        disable += "ObsoleteSdkInt"
        // Dependency versions are pinned deliberately (AGP/Kotlin/KSP must stay in
        // lockstep; targetSdk is a platform constraint). "A newer version exists"
        // is not actionable here.
        disable += "GradleDependency"
        disable += "AndroidGradlePluginVersion"
    }

    // Tests live in the repo-root tests/ tree rather than alongside the sources,
    // so the module tree contains only shipping code.
    sourceSets {
        getByName("test") {
            java.setSrcDirs(listOf("../tests/android-core/unit/kotlin"))
        }
        getByName("androidTest") {
            java.setSrcDirs(listOf("../tests/android-core/instrumented/kotlin"))
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.test.core)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
}
