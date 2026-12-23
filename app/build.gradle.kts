import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.rfcard.viewer"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.rfcard.viewer"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // No release keystore in the repo: sign with the debug key so the APK installs for testing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The read-only root helper (helper/, C), built with the NDK into the APK's assets.
val helperOut = layout.buildDirectory.dir("generated/helper")
val buildHelper by tasks.registering(Exec::class) {
    val source = rootProject.file("helper")
    inputs.files(fileTree(source) { include("*.c", "*.h", "build.sh") })
    outputs.dir(helperOut)
    val local = Properties().apply {
        rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
    environment("ANDROID_HOME", local.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME").orEmpty())
    environment("ANDROID_NDK_HOME", System.getenv("ANDROID_NDK_HOME").orEmpty())
    commandLine("sh", File(source, "build.sh").absolutePath, helperOut.get().asFile.absolutePath)
}
android.sourceSets.getByName("main").assets.srcDir(helperOut.get().asFile)
tasks.named("preBuild") { dependsOn(buildHelper) }

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
