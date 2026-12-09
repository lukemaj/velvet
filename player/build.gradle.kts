plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.velvet.player"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    api(project(":core:model"))
    api(project(":core:stremio"))
    api(project(":core:storage"))

    api(libs.media3.common)
    api(libs.media3.exoplayer)
    api(libs.media3.datasource.okhttp)
    api(libs.media3.ui)
    implementation(libs.jellyfin.media3.ffmpeg)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.room.runtime)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

// Script tests (CueGateScriptTest, ResumeProofEvalScriptTest, FixtureLinesScriptTest) run the
// bench scripts, so a script-only change must rerun the unit tests.
tasks.withType<Test>().configureEach {
    inputs.dir(rootProject.file("scripts/bench"))
        .withPropertyName("benchScripts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
