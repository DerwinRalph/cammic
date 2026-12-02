import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.networkmic.app"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.cammic.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 2
        versionName = "2.0"
    }

    // Release signing: the key and its passwords live outside the repository, in
    // %USERPROFILE%\.cammic\signing.properties (storeFile, storePassword, keyAlias, keyPassword).
    // Without that file, release builds are simply left unsigned.
    val signing = File(System.getProperty("user.home"), ".cammic/signing.properties")
    if (signing.exists()) {
        val p = Properties().apply { signing.inputStream().use { load(it) } }
        signingConfigs {
            create("release") {
                storeFile = file(p.getProperty("storeFile"))
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        }
        buildTypes {
            getByName("release") {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
}
