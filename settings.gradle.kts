pluginManagement {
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

rootProject.name = "tapir"

include(":app", ":adb", ":hand")
include(":lab-hand")
include(":lab-adb")
include(":direct")
include(":lab-direct")
include(":llm")
include(":lab-llm")
include(":cloud")
include(":pilot")
