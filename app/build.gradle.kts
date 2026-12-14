plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "dev.opencharm.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.opencharm.app"
        minSdk = 27
        // The watch runs Android 8.1; target it so the launcher keeps 8.1 behaviour.
        targetSdk = 27
        // CI's release workflow passes the build number; local builds are build 1.
        // Release build N has versionCode N*10, so a rollback package can sit
        // just above it (N*10+1) and still install over a bad build N.
        val build = (findProperty("buildNumber") as String?)?.toInt() ?: 1
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: build * 10
        versionName = (findProperty("versionName") as String?) ?: "0.1.$build"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Releases must all carry the same signature or Android refuses the update.
    // The release key lives in the repo's Actions secrets; without it (forks,
    // branch builds) the APK is signed with the throwaway debug key.
    val keystore = System.getenv("RELEASE_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = keystore
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "opencharm"
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD") ?: System.getenv("RELEASE_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        abortOnError = false
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi")
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
}

dependencies {
    implementation(project(":muse-core"))
    implementation(project(":kip"))
    implementation(project(":kasa"))
    implementation(project(":otp"))
    implementation(project(":intents"))
    implementation(project(":library"))
    implementation(project(":nav"))
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // The emulator test rig (screens, panel, plugins); see .github/workflows/emulator.yml.
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
