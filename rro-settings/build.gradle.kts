plugins {
    alias(libs.plugins.android.application)
    id("rro.conditional-overlay")
}

// First value in each dimension is the Base App default (Layer 0).
// Add new overlays simply by creating folders under `rro-settings/overlays/<spec>/res/`.
rroOverlays.configure {
    targetPackage = "com.example.lifecycleapp"

    dimension("steering", "persist.vendor.car.steering", listOf("LHD", "RHD"))
    dimension("region", "persist.vendor.car.region", listOf("KOR", "USA", "EUR"))
    dimension("fuel", "persist.vendor.car.fuel", listOf("GASOLINE", "EV", "HEV"))

    targetResourceDirs(
        rootProject.file("app/src/main/res"),
        rootProject.file("common-ui-settings/src/main/res"),
        rootProject.file("feature-door/src/main/res"),
        rootProject.file("feature-seat/src/main/res"),
        rootProject.file("feature-home/src/main/res")
    )
}
