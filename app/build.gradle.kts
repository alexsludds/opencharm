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
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so CI can hand out an installable APK.
            signingConfig = signingConfigs.getByName("debug")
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
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}
