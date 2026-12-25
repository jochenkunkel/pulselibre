pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "PulseLibre"
include(":app", ":datenaggregation", ":wearable-core", ":wearable-cirqa", ":wearable-android", ":wearable-cirqa-android", ":sportanalysis", ":gamification")
