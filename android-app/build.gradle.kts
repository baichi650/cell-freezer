plugins {
    alias(libs.plugins.android.application) apply false
    // `kotlin.android` must NOT be declared: AGP 9 bundles Kotlin support.
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
}
