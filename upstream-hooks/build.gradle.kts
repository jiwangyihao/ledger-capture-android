plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinAndroid)
}

val upstreamRoot = rootProject.file("vendor/AutoAccounting")
val generatedUpstreamDir = layout.buildDirectory.dir("generated/upstreamHooks/kotlin")

/**
 * Zero-patch Gradle composition of upstream AutoAccounting Xposed hooks.
 * Selects only the pure capture hooks (core, alipay, android, sms, wechat) and minimal
 * shared constants/helpers from vendor/AutoAccounting without modifying the submodule.
 */
val syncUpstreamHookSources by tasks.registering(Sync::class) {
    into(generatedUpstreamDir)

    from(File(upstreamRoot, "app/src/main/java")) {
        include("net/ankio/auto/xposed/core/**")
        include("net/ankio/auto/xposed/hooks/alipay/**")
        include("net/ankio/auto/xposed/hooks/android/**")
        include("net/ankio/auto/xposed/hooks/sms/**")
        include("net/ankio/auto/xposed/hooks/wechat/**")
        // Replaced by our 100% lossless bridge adapter in src/main/java (0 patches to submodule)
        exclude("net/ankio/auto/xposed/core/utils/AnalysisUtils.kt")
        exclude("net/ankio/auto/xposed/core/README.md")
    }

    from(File(upstreamRoot, "server/src/main/java")) {
        include("org/ezbook/server/constant/DataType.kt")
        include("org/ezbook/server/constant/DefaultData.kt")
        include("org/ezbook/server/constant/LogLevel.kt")
        include("org/ezbook/server/constant/Setting.kt")
        include("org/ezbook/server/db/model/LogModel.kt")
        include("org/ezbook/server/log/BaseLogger.kt")
        include("org/ezbook/server/log/ILogger.kt")
        include("org/ezbook/server/tools/MD5HashTable.kt")
        include("org/ezbook/server/tools/MemoryCache.kt")
        include("org/ezbook/server/tools/CoroutinesUtils.kt")
    }
}

android {
    namespace = "net.ankio.auto"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "APPLICATION_ID", "\"top.jwyihao.ledgercapture\"")
        buildConfigField("String", "VERSION_NAME", "\"0.3.1-dev.3\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }

    sourceSets {
        getByName("main") {
            kotlin.srcDir(generatedUpstreamDir)
        }
    }
}

tasks.matching { it.name.startsWith("compile") && it.name.endsWith("Kotlin") }.configureEach {
    dependsOn(syncUpstreamHookSources)
}

dependencies {
    implementation(project(":dex"))
    implementation(libs.core.ktx)
    implementation(libs.gson)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.room.runtime)
    implementation(libs.toaster)
    implementation(libs.xmltojson)
    compileOnly(libs.xposed)

    testImplementation(libs.junit)
}
