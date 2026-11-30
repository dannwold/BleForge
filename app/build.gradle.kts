plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI sets APP_VERSION_NUMBER=$((github.run_number + 9)) so Run 18 -> v1.0.27, Run 19 -> v1.0.28, etc.
val appVersionNumber = System.getenv("APP_VERSION_NUMBER")?.toIntOrNull()
    ?: System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.plus(9)
    ?: 26
val githubRepo = System.getenv("GITHUB_REPOSITORY")?.takeIf { it.isNotBlank() } ?: "dannwold/BleForge"

android {
    namespace = "com.bleforge.app"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.bleforge.app"
        minSdk = 31
        targetSdk = 37
        versionCode = appVersionNumber
        versionName = "1.0.$appVersionNumber"
        buildConfigField("String", "GITHUB_REPO", "\"$githubRepo\"")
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
    implementation(project(":core:model"))
    implementation(project(":core:ui"))
    implementation(project(":core:database"))
    implementation(project(":feature:bluetooth"))
    implementation(project(":feature:dashboard"))
    implementation(project(":feature:inspector"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
