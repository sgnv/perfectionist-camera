buildscript {
    // AGP's built-in Kotlin support uses the version found here; it must match the Compose compiler plugin.
    dependencies { classpath(libs.kotlin.gradle.plugin) }
}
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
