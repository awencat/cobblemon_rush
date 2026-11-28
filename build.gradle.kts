plugins {
    id("fabric-loom") version "1.11.8"
    kotlin("jvm") version "2.4.20"
}

group = "rush"
version = "0.4.10-fixserever"

repositories {
    mavenCentral()
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") }
        filter { includeGroup("maven.modrinth") }
    }
}

dependencies {
    minecraft("com.mojang:minecraft:1.21.1")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.20.1")
    modImplementation("net.fabricmc.fabric-api:fabric-api:0.116.18+1.21.1")
    modImplementation("net.fabricmc:fabric-language-kotlin:1.14.1+kotlin.2.4.20")

    val localCobblemon = fileTree("../服务端/mods") {
        include("*Cobblemon-fabric-1.8.4+1.21.1.jar")
    }.files.singleOrNull()
    if (localCobblemon == null) {
        modImplementation("maven.modrinth:MdwFAVRL:PdOzYHKU")
    } else {
        modImplementation(files(localCobblemon))
    }
}

kotlin {
    jvmToolchain(21)
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}
