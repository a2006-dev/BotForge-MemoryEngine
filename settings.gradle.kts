pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "BotForge-MemoryEngine"
include(":memory-core", ":memory-storage-jvm", ":memory-storage-android")
