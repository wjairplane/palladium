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
        // the release workflow passes -PversionCode=<run number> -PversionName=<input>; local builds keep these defaults
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "0.1"
        // the commit this build was made from (CI sets GITHUB_SHA): the self-test report names it
        // debug and preview builds show the Debug group in Settings (self-test, diagnostics log, profiler); release hides it
        buildConfigField("boolean", "DEV_TOOLS", "true")
        buildConfigField("String", "GIT_COMMIT", "\"${(System.getenv("GITHUB_SHA") ?: "local").take(7)}\"")
        val buildNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull
            ?.takeIf { number -> number.all { it in '0'..'9' } }.orEmpty()
        buildConfigField("String", "BUILD_NUMBER", "\"$buildNumber\"")
    }
    buildFeatures { buildConfig = true }
    // Release signing comes from the environment (or gradle properties of the same names), only when all three are present; without them
    // the release APK is built unsigned. The key password is the keystore password (PKCS12). Never commit a keystore.
    fun setting(name: String): String? = (System.getenv(name) ?: project.findProperty(name) as String?)?.takeIf { it.isNotEmpty() }
    val keystoreFile = setting("PALLADIUM_KEYSTORE_FILE")
    val keystorePassword = setting("PALLADIUM_KEYSTORE_PASSWORD")
    val keyAlias = setting("PALLADIUM_KEY_ALIAS")
    val releaseSigning = if (keystoreFile != null && keystorePassword != null && keyAlias != null) signingConfigs.create("release") {
        storeFile = file(keystoreFile); storePassword = keystorePassword; this.keyAlias = keyAlias; keyPassword = keystorePassword
    } else null
    buildTypes {
        release {
            // DEV_TOOLS false: no Debug group in Settings, no diagnostics log (file, memory, logcat), no profiler, no stall watchdog, no adb extras
            buildConfigField("boolean", "DEV_TOOLS", "false")
            isMinifyEnabled = true; isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = releaseSigning
        }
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
