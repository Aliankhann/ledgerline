// QE-owned test project. Everything under tests/ is written by the QE agent from approved stories,
// before implementation. Dev agents must not edit these files (see scripts/check-test-ownership.sh).
//
// Suites (all share one Gradle source set so fixtures and generators are reusable):
//   tests/spec      acceptance tests, one spec per story (L-01 ... L-14)
//   tests/property  invariant tests and generators (the eight invariants in CLAUDE.md)
//   tests/chaos     failure scenarios; tagged Integration, need Docker
//   tests/support   shared generators, builders, Testcontainers helpers
//   tests/fixtures  data files; tax fixtures must cite their published source

plugins {
    alias(libs.plugins.pitest)
}

sourceSets {
    test {
        kotlin.srcDirs("spec/kotlin", "property/kotlin", "chaos/kotlin", "support/kotlin")
        resources.srcDirs("fixtures")
    }
}

dependencies {
    testImplementation(project(":core"))
    testImplementation(project(":ledger"))
    testImplementation(project(":calc"))
    testImplementation(project(":ingest"))
    testImplementation(project(":app"))

    testImplementation(libs.bundles.kotest)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.core)
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.testcontainers.postgres)
    testImplementation(libs.testcontainers.redpanda)
    testImplementation(libs.testcontainers.toxiproxy)
    testImplementation(libs.postgres)
    testImplementation(libs.kafka.clients)
}

fun registerSuite(
    name: String,
    pkg: String,
    description: String,
) = tasks.register<Test>(name) {
    this.description = description
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("$pkg.*") }
}

registerSuite("specTest", "dev.ledgerline.spec", "Story acceptance tests")
registerSuite("propertyTest", "dev.ledgerline.property", "Invariant property tests")
registerSuite("chaosTest", "dev.ledgerline.chaos", "Chaos scenarios (run with -PincludeIntegration)")
// L-12 AC9: one command runs AC3 to AC8. AC5 and AC8 live in the chaos package; AC3, AC4, AC6 and AC7 are in
// L12CrashRecoverySpec (spec package, which `specTest` also runs), so `chaosTest` selects that spec as well.
tasks.named<Test>("chaosTest") { filter { includeTestsMatching("dev.ledgerline.spec.L12CrashRecoverySpec") } }

// Testcontainers (1.20.4, and still 1.21.3: checked 2026-11-19 by removing this block) asks Docker for API 1.32 by
// default; Docker Engine 29 refuses anything below 1.40 ("client version 1.32 is too old"). Pin a version both
// sides accept. Remove only once an integration run passes without it.
tasks.withType<Test>().configureEach {
    systemProperty("api.version", "1.44")
    environment("DOCKER_API_VERSION", "1.44")
}

// Surface test stdout (timings printed by perf tests) in CI logs.
tasks.withType<Test>().configureEach {
    testLogging {
        events("standard_out", "failed")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Mutation testing (report-only, separate from `build`): run `./gradlew :tests:pitest` (make mutation).
// Mutates ledger/ and calc/ using the non-Docker spec and property tests. No mutationThreshold: owner gate C9 is
// still PROPOSED (70%).
pitest {
    pitestVersion.set("1.17.1")
    junit5PluginVersion.set(libs.versions.pitest.junit5)
    // -PpitestTargets=dev.ledgerline.calc.Acb* narrows a run while iterating.
    val defaultTargets = listOf("dev.ledgerline.ledger.*", "dev.ledgerline.calc.*")
    targetClasses.set((findProperty("pitestTargets") as String?)?.split(",") ?: defaultTargets)
    targetTests.set(listOf("dev.ledgerline.spec.*", "dev.ledgerline.property.*"))
    mainSourceSets.set(listOf(project(":ledger").sourceSets["main"], project(":calc").sourceSets["main"]))
    // Kotest tags are Kotest-level, not JUnit tags: skip Integration (Docker) specs the same way `test` does.
    // Disable Kotest's per-run classpath autoscan (ClassGraph): it takes seconds per mutant and trips Pitest timeouts.
    // The tests project has no ProjectConfig, so nothing is lost.
    jvmArgs.set(
        listOf(
            "-Dkotest.tags=!Integration",
            "-Dkotest.framework.classpath.scanning.autoscan.disable=true",
            "-Dkotest.framework.classpath.scanning.config.disable=true",
        ),
    )
    outputFormats.set(listOf("XML", "HTML"))
    timestampedReports.set(false)
    threads.set(2)
}
