plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val unsignedVerification = providers.gradleProperty("qingluUnsignedRelease").orNull == "true"
val releaseStore = providers.environmentVariable("LITEREC_RELEASE_KEYSTORE").orNull
val releaseStorePassword = providers.environmentVariable("LITEREC_RELEASE_STORE_PASSWORD").orNull
val releaseAlias = providers.environmentVariable("LITEREC_RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("LITEREC_RELEASE_KEY_PASSWORD").orNull
val releaseSigningReady = !unsignedVerification &&
    listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { !it.isNullOrBlank() }

android {
    namespace = "com.literec"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.silkrec.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 10
        versionName = "1.3.0-beta.5"
        resourceConfigurations += listOf("en", "zh-rCN", "zh-rTW", "ja", "ko", "es", "pt-rBR", "ru", "de", "fr", "in")
    }

    signingConfigs {
        if (releaseSigningReady) create("publicRelease") {
            storeFile = file(checkNotNull(releaseStore))
            storePassword = releaseStorePassword
            keyAlias = releaseAlias
            keyPassword = releaseKeyPassword
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("publicRelease")
            vcsInfo { include = false }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    packaging {
        resources.excludes += setOf(
            "/DebugProbesKt.bin",
            "/META-INF/*.kotlin_module",
            "/META-INF/*.version",
            "/META-INF/versions/**",
            "/kotlin/**",
            "/kotlin-tooling-metadata.json"
        )
    }
}

tasks.matching { it.name == "packageRelease" || it.name == "packageReleaseBundle" }.configureEach {
    inputs.property("qingluUnsignedRelease", unsignedVerification)
    doFirst {
        check(releaseSigningReady || unsignedVerification) {
            "Configure the four LITEREC_RELEASE_* variables for a public build. " +
                "Use -PqingluUnsignedRelease=true to build an unsigned verification APK."
        }
    }
}

// Platform widgets only in the app. These dependencies are for host-side tests.
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.3.1")
}
