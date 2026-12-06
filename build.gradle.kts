import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// The libraries are currently published to JitPack. JitPack picks up the
// version from the repo label, resulting in all libraries from the repo
// having the same version in JitPack. Setting the version for all projects
// conveys this.
allprojects {
    group = "org.tree-ware.tree-ware-kotlin-elasticsearch"
    version = "0.5.0.0"
}

val elasticsearchVersion = "9.0.3"

plugins {
    kotlin("jvm") version "2.1.10"
    id("idea")
    id("org.tree-ware.core") version "0.6.1.0"
    id("java-library")
    id("maven-publish")
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation(libs.treeWareKotlinCore)
    implementation(kotlin("stdlib"))

    implementation("co.elastic.clients:elasticsearch-java:$elasticsearchVersion")
    // Used by main source to parse password/association JSON into nested document objects.
    implementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")

    testImplementation(libs.treeWareKotlinCoreTestFixtures)
    testImplementation(kotlin("test"))
    // Property-based tests mirror tree-ware-kotlin-core conventions
    // (kotest-property arbitrations + `runTest` for `checkAll`).
    testImplementation("io.kotest:kotest-property:5.9.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    // Binds the slf4j facade used by lighthousegames logging so that
    // `logRequests = true` output is observable in tests.
    testImplementation("org.slf4j:slf4j-simple:2.0.16")
    // Runs a single-node Elasticsearch for the `integrationTest`-tagged tests,
    // mirroring tree-ware-kotlin-mysql's testcontainers-based MySQL tests.
    testImplementation("org.testcontainers:elasticsearch:1.21.4")
    // Low-level REST client backing `ElasticsearchClient` in integration tests
    // (not transitively visible for compilation).
    testImplementation("org.elasticsearch.client:elasticsearch-rest-client:$elasticsearchVersion")
}

tasks.test {
    useJUnitPlatform {
        // Integration tests need a live Elasticsearch, so they are excluded
        // unless explicitly included: plain `./gradlew test` runs unit tests
        // only; `./gradlew test -DintegrationTests=include` runs live tests only.
        when (System.getProperty("integrationTests", "")) {
            "include" -> includeTags("integrationTest")
            else -> excludeTags("integrationTest")
        }
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}