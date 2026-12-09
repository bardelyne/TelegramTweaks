import java.util.Properties

plugins {
    alias(libs.plugins.agp.app)
}

// Release key lives in signing/ (git-ignored). Keep a backup: updates must be signed with the same key.
val signingDir = rootProject.file("signing")
val signingProps = Properties().apply {
    val f = File(signingDir, "keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "io.github.bardelyne.telegramtweaks"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.bardelyne.telegramtweaks"
        minSdk = 29
        targetSdk = 37
        versionCode = 10
        versionName = "0.8.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        if (signingProps.isNotEmpty()) create("release") {
            storeFile = File(signingDir, signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("storePassword")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            // DexKit is reached through reflection-free JNI, but keep it simple: no shrinking.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs["debug"]
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources { merges += "META-INF/xposed/*" }
        // Extract libdexkit.so to disk so it can be loaded from inside Telegram's process.
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.dexkit)
}
