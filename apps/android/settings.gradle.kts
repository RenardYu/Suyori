pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com[.]android.*")
                includeGroupByRegex("androidx[.].*")
                includeGroupByRegex("com[.]google[.]android[.].*")
                includeGroupByRegex("com[.]google[.]testing[.].*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com[.]android.*")
                includeGroupByRegex("androidx[.].*")
                includeGroupByRegex("com[.]google[.]android[.].*")
                includeGroupByRegex("com[.]google[.]testing[.].*")
            }
        }
        mavenCentral()
    }
}
rootProject.name = "MobileAgent"
include(":app")
