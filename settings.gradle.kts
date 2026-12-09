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
    ":core:data",
    ":player",
    ":app",
    ":feature:api",
    ":fake",
    ":ui",
    ":feature:home",
    ":feature:details",
    ":feature:search",
    ":feature:player",
    ":feature:account",
    ":tv",
    ":baselineprofile",
)
