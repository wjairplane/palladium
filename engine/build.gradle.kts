plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17); freeCompilerArgs.add("-Xjdk-release=17") } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    testImplementation(kotlin("test"))
}
tasks.test {
    useJUnitPlatform(); maxHeapSize = "1g"
    // -Pnoshapes: the whole suite on the reference (dictionary-only, no caches) paths; the results must be the same
    if (project.hasProperty("noshapes")) systemProperty("palladium.js.noshapes", "true")
    // -Pfuzz=N / -Pfuzzseed=S: more (or other) random programs in JsFuzzTest
    project.findProperty("fuzz")?.let { systemProperty("palladium.fuzz.programs", it.toString()) }
    project.findProperty("fuzzseed")?.let { systemProperty("palladium.fuzz.seed", it.toString()) }
    // show why a test failed in the console (CI logs otherwise only say "FAILED")
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
}
