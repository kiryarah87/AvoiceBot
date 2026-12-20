import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}


val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

fun keystoreValue(property: String, envName: String): String? {
    val fromFile = keystoreProperties.getProperty(property)?.takeIf { it.isNotBlank() }
    if (fromFile != null) return fromFile
    return System.getenv(envName)?.takeIf { it.isNotBlank() }
}

val releaseStoreFile = keystoreValue("storeFile", "VOICEBOT_STORE_FILE")
val releaseStorePassword = keystoreValue("storePassword", "VOICEBOT_STORE_PASSWORD")
val releaseKeyAlias = keystoreValue("keyAlias", "VOICEBOT_KEY_ALIAS")
val releaseKeyPassword = keystoreValue("keyPassword", "VOICEBOT_KEY_PASSWORD")
val hasReleaseKeystore = !releaseStoreFile.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "dev.voicebot.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.voicebot.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = 23
        versionName = "1.2.11"
        ndk {
            // The set-top box userspace is 32-bit (armeabi-v7a). The app is Kotlin
            // only; this filter keeps any future native library from shipping arm64.
            abiFilters += listOf("armeabi-v7a")
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                // The sideload keystore is not in the repo. Copy
                // keystore.properties.example to keystore.properties, or set
                // VOICEBOT_STORE_FILE, VOICEBOT_STORE_PASSWORD, VOICEBOT_KEY_ALIAS
                // and VOICEBOT_KEY_PASSWORD.
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        jniLibs {
            excludes += setOf("lib/arm64-v8a/**", "lib/x86/**", "lib/x86_64/**")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.work:work-runtime:2.9.1")
    testImplementation("junit:junit:4.13.2")
}
