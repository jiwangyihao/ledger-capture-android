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
        maven { url = uri("https://api.xposed.info/") }
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "ledger-capture-android"

// Direct zero-patch inclusion of upstream AutoAccounting :dex module
include(":dex")
project(":dex").projectDir = file("vendor/AutoAccounting/dex")

// Pure JVM wire protocol & cryptographic envelope module (X25519 + HKDF-SHA256 + AES-256-GCM + HMAC)
include(":wire-crypto")

// Zero-patch Gradle composition adapter wrapping upstream AutoAccounting Xposed hooks
include(":upstream-hooks")

// Minimal lossless Android capture app & LSPosed module
include(":app")
