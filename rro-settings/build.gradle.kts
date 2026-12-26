plugins {
    alias(libs.plugins.android.application)
    id("rro.conditional-overlay")
}

// Base fallback resources (Layer 0) live in `rro-settings/base/src/main/res/` (:rro-settings:base).
// Add new overlays simply by creating folders under `rro-settings/overlays/<spec>/res/`.
rroOverlays.configure {
    targetPackage = "com.example.lifecycleapp"
    apkNamePrefix = "SettingsRro"

    requiredSystemProperty(alias = "steering", name = "persist.vendor.car.steering") {
        values("LHD", "RHD")
    }
    requiredSystemProperty(alias = "region", name = "persist.vendor.car.region") {
        values("KOR", "USA", "EUR")
        group("overseas", "USA", "EUR")
    }
    requiredSystemProperty(alias = "fuel", name = "persist.vendor.car.fuel") {
        values("GASOLINE", "EV", "HEV")
        group("electrified", "EV", "HEV")
    }
}
