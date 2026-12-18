plugins { alias(libs.plugins.kotlin.jvm); alias(libs.plugins.kotlin.serialization); alias(libs.plugins.ktor) }
group = "com.firechannel"; version = "0.1.0"
application { mainClass.set("com.firechannel.catalog.MainKt") }
kotlin { jvmToolchain(22) }
dependencies {
    implementation(libs.ktor.server.core); implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation); implementation(libs.ktor.server.cors); implementation(libs.ktor.serialization.json)
    implementation(libs.serialization.json); implementation(libs.logback)
    implementation(libs.postgres); implementation(libs.hikari); implementation(libs.flyway.core); implementation(libs.flyway.postgres)
    testImplementation(libs.ktor.server.test.host); testImplementation(libs.kotlin.test)
    testImplementation(libs.json.schema.validator); testImplementation(libs.testcontainers.postgres)
}
tasks.test {
    reports.junitXml.required.set(true)
    // Testcontainers looks for /var/run/docker.sock; Docker Desktop on macOS puts it under ~/.docker/run.
    val desktop = File(System.getProperty("user.home"), ".docker/run/docker.sock")
    if (System.getenv("DOCKER_HOST") == null && !File("/var/run/docker.sock").exists() && desktop.exists()) {
        environment("DOCKER_HOST", "unix://${desktop.path}")
        environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
    }
}
// Flyway finds its SQL resolver through META-INF/services; the fat jar must merge those files from every jar,
// or migrations are skipped as "not following the filename convention" (seen 2026-12-17).
tasks.withType<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar> { mergeServiceFiles() }
