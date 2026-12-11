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

dependencies {
    // X25519 for Noise: Android 8.1 has no JCA X25519, Tink's is pure Java.
    // The app supplies tink-android; desktop tests use the plain JVM build.
    compileOnly("com.google.crypto.tink:tink:1.24.0")
    testImplementation("com.google.crypto.tink:tink:1.24.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    // The interop tests run Meta's own Python SDK as the other side.
    systemProperty("museSdk", System.getProperty("museSdk") ?: System.getenv("MUSE_SDK") ?: "")
    systemProperty("python", System.getProperty("python") ?: System.getenv("PYTHON") ?: "python3")
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
