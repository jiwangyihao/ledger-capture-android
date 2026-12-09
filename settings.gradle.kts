pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ledger-capture-android"

// Pure JVM wire protocol & cryptographic envelope module (X25519 + HKDF-SHA256 + AES-256-GCM + HMAC)
include(":wire-crypto")

include(":app")
