pluginManagement {
    includeBuild("rro-settings/build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "LifecycleApp"
include(":app")
include(":plugin-light")
include(":core-item-contract")
include(":common-ui-settings")
include(":feature-door")
include(":feature-seat")
include(":feature-home")
include(":rro-settings")
include(":rro-settings:base")

