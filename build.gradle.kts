import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("net.fabricmc.fabric-loom")
    id("dev.kikugie.loom-back-compat")
    id("org.jetbrains.kotlin.jvm")
}

version = "${property("mod_version")}+${property("minecraft_version")}"
group = property("maven_group") as String

base { archivesName = property("archives_base_name") as String }

repositories {
    mavenCentral()
    maven("https://api.modrinth.com/maven") {
        name = "Modrinth"
        content { includeGroup("maven.modrinth") }
    }
}

val bobby = "maven.modrinth:bobby:${property("bobby_version")}"
val lss = "maven.modrinth:lod-server-support:${property("lss_version")}"

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    loomx.applyMojangMappings()
    modImplementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_api_version")}")
    modImplementation("net.fabricmc:fabric-language-kotlin:${property("fabric_kotlin_version")}")

    // Compiled against only, never bundled. `-PtestMods=bobby,lss` loads them in the dev client or server.
    modCompileOnly(bobby)
    modCompileOnly(lss)
    val testMods = findProperty("testMods")?.toString()?.split(',').orEmpty()
    if ("bobby" in testMods) modLocalRuntime(bobby)
    if ("lss" in testMods) modLocalRuntime(lss)
    if ("voxy" in testMods) {
        modLocalRuntime("maven.modrinth:voxy:${property("voxy_version")}")
        modLocalRuntime("maven.modrinth:sodium:${property("sodium_version")}")
    }

    testImplementation("org.junit.jupiter:junit-jupiter:${property("junit_version")}")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_25 } }

val resourceProperties = listOf("minecraft_version", "loader_min", "fabric_api_min", "kotlin_min").associateWith { property(it) } + ("version" to version)

tasks.processResources {
    val properties = resourceProperties
    inputs.properties(properties)
    filesMatching("fabric.mod.json") { expand(properties) }
}

tasks.jar { from(rootProject.file("LICENSE"), rootProject.file("THIRD-PARTY-NOTICES")) }

// The test driver is left out of the jar unless asked for with -Pautotest.
if (!providers.gradleProperty("autotest").isPresent) {
    sourceSets.main { kotlin.exclude("com/skystormer/bobbyserverside/TestDriver.kt") }
} else {
    tasks.jar { archiveClassifier = "autotest" }
}
tasks.withType<JavaExec>().configureEach { System.getenv("BSS_TEST")?.let { systemProperty("bobbyserverside.test", it) }
    System.getenv("BSS_HEAP")?.let { maxHeapSize = it }
}

// The local test server (`-PtestMods=lss runServer`) keeps its world and settings apart from the client's.
loom { runs { named("server") { runDir("run-server") } } }
