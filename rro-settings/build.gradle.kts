plugins {
    alias(libs.plugins.android.application)
    id("rro.conditional-overlay")
}

// Base fallback resources (Layer 0) live in `rro-settings/base/src/main/res/` (:rro-settings:base).
// Add new overlays simply by creating folders under `rro-settings/overlays/<spec>/res/`.
rroOverlays.configure {
    targetPackage = "com.example.lifecycleapp"
    apkNamePrefix = "SettingsRro"

    dimension("steering", "persist.vendor.car.steering", listOf("LHD", "RHD"))
    dimension("region", "persist.vendor.car.region", listOf("KOR", "USA", "EUR"))
    dimension("fuel", "persist.vendor.car.fuel", listOf("GASOLINE", "EV", "HEV"))
}
