plugins {
    kotlin("jvm") version "2.2.10"
    application
}
group = "dev.localshare"
version = "1.1.1"
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
application { mainClass.set("dev.localshare.desktop.MainKt") }
dependencies {
    implementation(project(":core"))
    implementation("org.json:json:20260814")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
val sharedRoot = providers.gradleProperty("localshare.androidRoot").orNull?.let(::file) ?: file("../android")
val web = if (file("shared/web").isDirectory) file("shared/web") else sharedRoot.resolve("shared/web")
val syncWeb by tasks.registering(Sync::class) {
    from(web); into(layout.buildDirectory.dir("generated/resources/web"))
    doFirst { check(web.resolve("index.html").isFile) { "Missing authoritative shared/web assets" } }
}
sourceSets.main { resources.srcDir(layout.buildDirectory.dir("generated/resources")) }
tasks.processResources { dependsOn(syncWeb) }
tasks.test { testLogging { events("failed", "skipped"); showStandardStreams = true } }
tasks.register<Sync>("portableLibs") {
    dependsOn(tasks.jar)
    from(tasks.jar)
    from(configurations.runtimeClasspath)
    from("README.md", "THIRD_PARTY_NOTICES.md", "LICENSE")
    from("licenses") { into("licenses") }
    into(layout.buildDirectory.dir("portable-libs"))
}
