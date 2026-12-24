import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Same Firebase / Google OAuth config as the Mac app (app/Brokers/cloud-config.json, gitignored).
@Suppress("UNCHECKED_CAST")
val cloud: Map<String, String> = rootProject.file("../app/Brokers/cloud-config.json").let { f ->
    if (f.exists()) JsonSlurper().parse(f) as Map<String, String> else emptyMap()
}
fun cfg(k: String) = "\"" + (cloud[k] ?: "") + "\""
val appVersion = rootProject.file("../app/VERSION").takeIf { it.exists() }?.readText()?.trim() ?: "1.0.0"

android {
    namespace = "com.dobinkim.money"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.dobinkim.money"
        minSdk = 29
        targetSdk = 36
        versionName = appVersion
        versionCode = appVersion.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }
        buildConfigField("String", "FIREBASE_API_KEY", cfg("apiKey"))
        buildConfigField("String", "FIREBASE_PROJECT", cfg("projectId"))
        buildConfigField("String", "GOOGLE_CLIENT_ID", cfg("googleClientId"))
        buildConfigField("String", "GOOGLE_CLIENT_SECRET", cfg("googleClientSecret"))
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.browser:browser:1.6.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
