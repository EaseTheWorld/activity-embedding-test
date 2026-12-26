plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.example.rro"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
    }

    buildFeatures {
        buildConfig = false
        resValues = false
        shaders = false
    }
}
