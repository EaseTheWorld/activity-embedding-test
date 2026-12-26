plugins {
    alias(libs.plugins.android.application)
    id("rro.conditional-overlay")
}

enum class Steering { LHD, RHD }
enum class Region { KOR, USA, EUR }
enum class Fuel { GASOLINE, EV, HEV }

// Base fallback resources (Layer 0) live in `rro-settings/base/src/main/res/` (:rro-settings:base).
// Add new overlays simply by creating folders under `rro-settings/overlays/<dirPrefix>_<value|group>/res/`.
rroOverlays.configure {
    targetPackage = "com.example.lifecycleapp"
    apkNamePrefix = "SettingsRro"

    requiredSystemProperty<Steering>("persist.vendor.car.steering", dirPrefix = "steering")

    requiredSystemProperty<Region>("persist.vendor.car.region", dirPrefix = "region") {
        group("overseas", allExcept(Region.KOR))
    }

    requiredSystemProperty<Fuel>("persist.vendor.car.fuel", dirPrefix = "fuel") {
        group("electrified", allExcept(Fuel.GASOLINE))
    }
}
