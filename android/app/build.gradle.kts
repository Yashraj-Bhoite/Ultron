plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.yashraj.ultron"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yashraj.ultron"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "2.$buildNumber"
        ndk { abiFilters += listOf("arm64-v8a") } // Pixel phones
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the build machine's own key (kept in GitHub's build cache, never in the repo).
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
