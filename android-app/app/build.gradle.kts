plugins {
    alias(libs.plugins.android.application)
    // NO `kotlin.android`: AGP 9 has built-in Kotlin compilation and rejects the
    // standalone plugin. `kotlin.compose` is still required once Compose is enabled,
    // and `kotlin.serialization` for @Serializable DTOs.
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// ---------------------------------------------------------------------------
// Versioning
// ---------------------------------------------------------------------------
// `version.build` in the root project is part of the CONTROLLED release sequence.
// It is a hand-maintained counter: the release manager bumps it explicitly when a
// new build should be cut. Nothing in the build, in tests or in lint may write to it.
//
// This used to be computed as `existing + 1` and written back from `defaultConfig`,
// which runs during Gradle CONFIGURATION - so every invocation, including
// `lintDebug`, `testDebugUnitTest` and even an IDE sync, silently advanced the
// release number by one and dirtied the working tree. Version numbers must be a
// function of committed inputs only.
//
// Rules enforced here:
//   * minor stays fixed at 1 (1.x.y line);
//   * build is read from the file and must be a positive integer - a missing or
//     unparsable file FAILS the build instead of silently resetting to 0 and
//     re-issuing an already released versionCode;
//   * versionCode = 100000 + minor * 1000 + build, so it can never collide with the
//     old `10000 + 100 * minor + build` scheme (which topped out at 10147 here);
//   * versionName = 1.<minor>.<build>.
//
// `build` is capped at 999 so a build can never spill into the next minor's
// versionCode block.
val minor = 1
val buildFile = rootProject.file("version.build")
val build = buildFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
    ?: error(
        "version.build is missing or not an integer: ${buildFile.absolutePath}. " +
            "It is a controlled release counter - set it explicitly, do not delete it.",
    )
require(build in 1..999) {
    "version.build must be within 1..999, was $build (${buildFile.absolutePath})"
}

android {
    namespace = "com.freezer.mobile"
    // 37 is required by io.github.kyant0:backdrop 2.x (minCompileSdk=37). AGP 9.5.2
    // is the version that supports it; the previous AGP 8.7.3 capped out at 35.
    compileSdk = 37

    defaultConfig {
        applicationId = "com.freezer.mobile"
        minSdk = 26
        // Stays below compileSdk on purpose: targetSdk 37 would opt the app into
        // Android 17 behaviour changes (edge-to-edge enforcement, stricter background
        // limits) that this release has not been tested against.
        targetSdk = 35
        // Derived ONLY from the committed counter above; never written back here.
        versionCode = 100000 + minor * 1000 + build
        versionName = "1.$minor.$build"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signing is documented in README.md; the keystore is intentionally not
            // committed and no release signing config is hard-coded here.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // `kotlinOptions { jvmTarget }` is gone: AGP 9 owns the Kotlin compile and the
    // Java toolchain set above is what it uses. Setting jvmToolchain() here instead
    // would make Gradle try to resolve a toolchain and fail in this offline setup.

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/*.kotlin_module",
            )
        }
    }

    sourceSets {
        getByName("test") {
            resources.srcDir("src/test/resources")
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)

    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.coil.compose)

    // Liquid Glass. Replaces Haze 1.6.10:
    //  - Haze's glass modules (2.x) require compileSdk 37 and are unusable together
    //    with compileSdk 35, and its 1.6.10 fallback only blurs (no refraction);
    //  - Backdrop 2.0.1 provides the real lens/refraction pass and is the reason the
    //    whole toolchain moved to AGP 9 / compileSdk 37.
    implementation(libs.backdrop)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
}
