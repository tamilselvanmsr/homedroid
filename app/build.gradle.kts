import java.util.Properties

plugins {
    id("com.android.application")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

/**
 * Release signing key: from keystore.properties (see keystore.properties.example; never
 * committed) or, in CI, from HOMEDROID_KEYSTORE* environment variables. Without either,
 * release builds use the debug key, which is fine for local testing but can't update an
 * install signed with the real key.
 */
val releaseKey: Map<String, String>? = run {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) {
        val p = Properties().apply { file.inputStream().use(::load) }
        p.stringPropertyNames().associateWith { p.getProperty(it) }
    } else {
        System.getenv("HOMEDROID_KEYSTORE")?.let { path ->
            mapOf(
                "storeFile" to path,
                "storePassword" to System.getenv("HOMEDROID_KEYSTORE_PASSWORD").orEmpty(),
                "keyAlias" to System.getenv("HOMEDROID_KEY_ALIAS").orEmpty(),
                "keyPassword" to System.getenv("HOMEDROID_KEY_PASSWORD").orEmpty(),
            )
        }
    }
}

/**
 * Where the app looks for its own updates: this checkout's GitHub repository. A fork signs with its
 * own key, so it can only ever update from its own releases. CI sets GITHUB_REPOSITORY; elsewhere
 * pass -PupdateRepo=owner/name.
 */
val updateRepo: String = (providers.gradleProperty("updateRepo").orNull ?: System.getenv("GITHUB_REPOSITORY") ?: "tamilselvanmsr/homedroid")
    .also { require(Regex("[A-Za-z0-9-]+/[A-Za-z0-9._-]+").matches(it)) { "updateRepo must be owner/name, not $it" } }

android {
    namespace = "dev.homedroid"
    compileSdk = 36

    defaultConfig {
        // Hardware checks can run beside the release install without replacing its data.
        applicationId = if (providers.gradleProperty("cameraTest").orNull == "true") "dev.homedroid.cameratest" else "dev.homedroid"
        minSdk = 26
        targetSdk = 36
        // Reserve ten Android version codes per release (2.2.0 = 22000, 0.9.9 = 9090).
        versionCode = 22000
        versionName = "2.2.0"
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
        testInstrumentationRunner = "dev.homedroid.CameraHardwareTest"
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        releaseKey?.let { key ->
            create("release") {
                storeFile = file(key.getValue("storeFile"))
                storePassword = key.getValue("storePassword")
                keyAlias = key.getValue("keyAlias")
                keyPassword = key.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // One APK per ABI keeps downloads small; the universal APK is for convenience.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    packaging {
        jniLibs {
            // The daemons are executables disguised as lib*.so. They must be extracted to
            // nativeLibraryDir (the only exec-allowed location for targetSdk >= 29) and left unstripped.
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
