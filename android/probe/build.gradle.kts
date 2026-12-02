// Developer tool: reports which lenses and encoders a phone exposes. Not shipped.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.networkmic.probe"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.networkmic.probe"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
