plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "app.palladium.browser"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.palladium.browser"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        // the commit this build was made from (CI sets GITHUB_SHA): the self-test report names it
        // debug and preview builds show the Debug group in Settings (self-test, diagnostics log, profiler); release hides it
        buildConfigField("boolean", "DEV_TOOLS", "true")
        buildConfigField("String", "GIT_COMMIT", "\"${(System.getenv("GITHUB_SHA") ?: "local").take(7)}\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release { buildConfigField("boolean", "DEV_TOOLS", "false"); isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") }
        // For judging speed on a phone: the debug build without the debuggable flag, so ART compiles the app fully (a debuggable app
        // runs with JIT optimisation limited and no ahead-of-time compilation). Same application id and debug signing as debug.
        create("preview") {
            initWith(getByName("debug"))
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("debug")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(project(":engine"))
    testImplementation("junit:junit:4.13.2")
}
