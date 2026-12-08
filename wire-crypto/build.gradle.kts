plugins {
    `java-library`
    alias(libs.plugins.kotlinJvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(libs.bcprov)
    api(libs.gson)

    testImplementation(libs.junit)
}

tasks.register("writeInteropClasspath") {
    dependsOn("jar")
    doLast {
        val cp = (configurations.runtimeClasspath.get().files + tasks.named("jar").get().outputs.files)
            .joinToString(File.pathSeparator) { it.absolutePath }
        val out = layout.buildDirectory.file("interop-classpath.txt").get().asFile
        out.parentFile.mkdirs()
        out.writeText(cp)
    }
}
