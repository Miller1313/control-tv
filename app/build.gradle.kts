plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// On GitHub, every build gets the run number as its version, matching the release tag build-N.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 3

android {
    namespace = "com.miller.controltv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.miller.controltv"
        minSdk = 26
        targetSdk = 34
        versionCode = buildNumber
        versionName = "3.$buildNumber"
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = "controltv123"
            keyAlias = "controltv"
            keyPassword = "controltv123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/BCKEY.DSA", "META-INF/BCKEY.SF",
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    // Same BouncyCastle flavour as libadb, so the classes do not clash
    implementation("org.bouncycastle:bcprov-jdk15to18:1.81")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    // ADB over Wireless debugging (pairing code + TLS), used for the advanced tools
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
