plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.example.rro"
    compileSdk = 37
    enableKotlin = false

    defaultConfig {
        minSdk = 37
    }
}
