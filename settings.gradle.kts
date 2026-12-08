pluginManagement {
    repositories {
        google()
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

rootProject.name = "velvet"

include(
    ":core:model",
    ":core:stremio",
    ":core:storage",
    ":player",
    ":app",
    ":feature:api",
    ":fake",
    ":ui",
    ":feature:home",
    ":feature:details",
    ":feature:search",
    ":feature:player",
    ":tv",
    ":baselineprofile",
)
