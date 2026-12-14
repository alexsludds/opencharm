pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google\\.android.*")
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.google\\.testing.*")
                includeGroupByRegex("com\\.google\\.prefab.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        kotlin("jvm") version "2.2.20"
        kotlin("android") version "2.2.20"
        id("com.android.application") version "8.13.0"
    }
}
dependencyResolutionManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google\\.android.*")
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.google\\.testing.*")
                includeGroupByRegex("com\\.google\\.prefab.*")
            }
        }
        mavenCentral()
    }
}
rootProject.name = "opencharm"
include(":muse-core", ":kip", ":kasa", ":otp", ":intents", ":library", ":nav")
// The Android app needs the Android SDK. CI has it; a machine without it
// still builds and tests the protocol modules.
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
if (hasAndroidSdk) include(":app")
// Without the SDK, type-check the app's Kotlin against Android 8.1's framework classes.
else include(":appcheck")
