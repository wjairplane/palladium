plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies { implementation(project(":engine")) }
application { mainClass.set("app.palladium.desktop.RenderKt") }

// test262 conformance run: gradlew :desktop:test262 -Pt262="--root /home/user/test262 --jobs 4 built-ins/Array" (see NOTES-test262.md)
tasks.register<JavaExec>("test262") {
    group = "verification"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("app.palladium.desktop.Test262")
    jvmArgs("-Xmx512m")
    args((project.findProperty("t262") as String? ?: "").split(" ").filter { it.isNotEmpty() })
}
