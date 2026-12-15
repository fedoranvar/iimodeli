pluginManagement { repositories { google(); gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "iimodeli"
include(":core")

include(":android-sdk", ":android-provider")
include(":app")
