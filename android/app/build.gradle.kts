plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "net.webstas.sleepsense"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "net.webstas.sleepsense"
        minSdk = 28
        targetSdk = 37
        versionCode = 19
        versionName = "0.8.6"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

// Bundle the watch app so the "Install watch app" button can hand it to the Pebble app. Run
// `pebble build` first; if the watch app has not been built, this leaves the bundle as it is.
val syncWatchApp by tasks.registering(Copy::class) {
    val source = rootProject.file("../build/PebbleSleepSense.pbw")
    onlyIf { source.exists() }
    from(source)
    rename { "watch.pbw" }
    into("src/main/assets")
}
tasks.named("preBuild") { dependsOn(syncWatchApp) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.google.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.health.connect)
    implementation(libs.pebblekit.client)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.paho.mqtt)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // the real org.json for unit tests (Android's is only a stub there)
}
