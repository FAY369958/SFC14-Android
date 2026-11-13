plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.sfc14.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sfc14.app"
        minSdk = 23
        targetSdk = 35
        versionCode = 11
        versionName = "1.0.0-alpha11"
    }
}
dependencies {
    implementation("org.jsoup:jsoup:1.18.3")
    testImplementation("junit:junit:4.13.2")
}
kotlin { jvmToolchain(17) }
