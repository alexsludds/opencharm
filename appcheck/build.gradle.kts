// Compiles app/src/main/kotlin against Android 8.1 (API 27) framework
// classes, so the launcher code type-checks on machines without the
// Android SDK. The real APK is built by :app in CI.
plugins {
    kotlin("jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
}

sourceSets["main"].kotlin.srcDir("../app/src/main/kotlin")

dependencies {
    compileOnly("org.robolectric:android-all:8.1.0-robolectric-4611349")
    implementation(project(":muse-core"))
    implementation(project(":kip"))
    implementation(project(":kasa"))
    implementation(project(":otp"))
    implementation(project(":intents"))
    implementation(project(":library"))
    implementation(project(":nav"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}
