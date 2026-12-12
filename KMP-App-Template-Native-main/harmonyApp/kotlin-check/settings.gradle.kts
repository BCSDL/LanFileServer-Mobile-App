pluginManagement {
    repositories {
        maven("https://maven.eazytec-cloud.com/nexus/repository/maven-releases/") {
            content { includeGroupByRegex("org[.]jetbrains[.]kotlin.*") }
        }
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories {
        maven("https://maven.eazytec-cloud.com/nexus/repository/maven-releases/") {
            content { includeGroupByRegex("org[.]jetbrains[.]kotlin.*") }
        }
        mavenCentral()
    }
}
rootProject.name = "lanfile-kotlin-check"
