plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.openai.sfc14"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openai.sfc14"
        minSdk = 23
        targetSdk = 35
        versionCode = 29
        versionName = "0.9.22-alpha"
    }

    compileOptions {
        // java.time (Instant / Duration) is used by the backtest engine; on
        // API < 26 it must be desugared or the app crashes at runtime.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    testLogging {
        events("failed", "passed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
