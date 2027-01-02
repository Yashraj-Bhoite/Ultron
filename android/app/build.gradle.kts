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

    val keyFile = file("${System.getProperty("user.home")}/ultron-signing/ultron.keystore")
    signingConfigs {
        create("ultron") {
            storeFile = keyFile
            storePassword = "android"
            keyAlias = "ultron"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Key made once on GitHub's build machine and kept in its cache (never in the repo).
            signingConfig = signingConfigs.getByName(if (keyFile.exists()) "ultron" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    testImplementation("junit:junit:4.13.2")
}
