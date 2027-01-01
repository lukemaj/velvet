import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.util.Properties

abstract class CopyLicenseAssetsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val licenseFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().asFile.resolve("licenses")
        target.deleteRecursively()
        target.mkdirs()
        licenseFiles.files.forEach { src ->
            src.copyTo(target.resolve(src.name), overwrite = true)
        }
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.androidx.baselineprofile)
}

val repoVersion: String = providers.fileContents(rootProject.layout.projectDirectory.file("VERSION"))
    .asText
    .get()
    .trim()

// Local-only third-party API keys (never committed; empty in public/CI builds).
val localProps: Properties = Properties().apply {
    providers.fileContents(rootProject.layout.projectDirectory.file("local.properties"))
        .asText
        .orNull
        ?.let { load(it.reader()) }
}

fun optionalLocalKey(propName: String, envName: String): String =
    (localProps.getProperty(propName) ?: providers.environmentVariable(envName).orNull ?: "")
        .trim()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

val traktClientId: String = optionalLocalKey("velvet.trakt.clientId", "VELVET_TRAKT_CLIENT_ID")
val mdbListApiKey: String = optionalLocalKey("velvet.mdblist.apiKey", "VELVET_MDBLIST_API_KEY")
val elevenLabsApiKey: String = optionalLocalKey("velvet.elevenlabs.apiKey", "VELVET_ELEVENLABS_API_KEY")

android {
    // The code lives in com.velvet.tv.app so it cannot be mistaken for the
    // Milestone 1 debug harness in :app, which owns the com.velvet.tv package.
    namespace = "com.velvet.tv.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.velvet.tv"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = repoVersion

        buildConfigField("String", "TRAKT_CLIENT_ID", "\"$traktClientId\"")
        buildConfigField("String", "MDBLIST_API_KEY", "\"$mdbListApiKey\"")
        buildConfigField("String", "ELEVENLABS_API_KEY", "\"$elevenLabsApiKey\"")

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildTypes {
        debug {
            // Debug builds install beside a release build instead of replacing it.
            applicationIdSuffix = ".dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // Storage and launcher tests run against Android's own classes under Robolectric.
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

baselineProfile {
    // The profile is generated on request and committed, not on every build.
    automaticGenerationDuringBuild = false
    saveInSrc = true
}

androidComponents {
    onVariants { variant ->
        val taskName = "copy${variant.name.replaceFirstChar(Char::uppercase)}LicenseAssets"
        val copyTask = tasks.register<CopyLicenseAssetsTask>(taskName) {
            licenseFiles.from(
                rootProject.file("LICENSE"),
                rootProject.file("THIRD_PARTY_NOTICES.md"),
                rootProject.file("licenses/LGPL-2.1.txt"),
                rootProject.file("licenses/APACHE-2.0.txt"),
                rootProject.file("licenses/MPL-2.0.txt"),
                rootProject.file("ui/licenses/FONTS-OFL.txt"),
            )
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copyTask, CopyLicenseAssetsTask::outputDir)
    }
}

dependencies {
    implementation(project(":feature:api"))
    implementation(project(":fake"))
    implementation(project(":ui"))
    implementation(project(":feature:home"))
    implementation(project(":feature:details"))
    implementation(project(":feature:search"))
    implementation(project(":feature:player"))
    implementation(project(":feature:account"))
    implementation(project(":player"))
    implementation(project(":core:data"))
    implementation(libs.room.runtime)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.tvprovider)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.kotlinx.coroutines.android)

    baselineProfile(project(":baselineprofile"))

    testImplementation(testFixtures(project(":core:data")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
}
