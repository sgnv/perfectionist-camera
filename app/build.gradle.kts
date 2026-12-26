import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The release key stays out of the repository, which is public. Without it the release build is unsigned.
val releaseKey = File(System.getProperty("user.home"), ".android/perfectionist-camera/keystore.properties")

android {
    namespace = "com.vick.toycamera"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.vick.toycamera"
        minSdk = 29
        targetSdk = 37
        versionCode = 2
        versionName = "1.1.0"
    }
    signingConfigs {
        if (releaseKey.exists()) create("release") {
            val key = Properties().apply { releaseKey.inputStream().use(::load) }
            storeFile = File(releaseKey.parentFile, key.getProperty("storeFile"))
            storePassword = key.getProperty("storePassword")
            keyAlias = key.getProperty("keyAlias")
            keyPassword = key.getProperty("keyPassword")
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.findByName("release") }
        // Installs next to the normal app, so trying a beta does not replace it.
        create("beta") {
            initWith(getByName("release"))
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta1"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.all { it.maxHeapSize = "2g"; it.maxParallelForks = 2; it.testLogging.showStandardStreams = true } }
}

dependencies {
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.exifinterface)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.mlkit.face.detection)
    testImplementation(libs.junit)
}
