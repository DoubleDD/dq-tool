rootProject.name = "dq-tool"

include("server", "common", "dpa-jdbc-shaded")

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}
