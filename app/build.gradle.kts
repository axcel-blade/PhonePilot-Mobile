import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Made by scripts/create-signing-key.ps1 and kept outside this repository.
val signingFolder = File(System.getProperty("user.home"), ".phonepilot-signing")
val signingFile = File(signingFolder, "signing.properties")

android {
    namespace = "app.phonepilot"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.phonepilot"
        minSdk = 30
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.0"
    }
    // Without the key, the release APK stays unsigned and Android refuses to install it.
    if (signingFile.exists()) {
        val signing = Properties().apply { signingFile.inputStream().use(::load) }
        signingConfigs.create("release") {
            storeFile = File(signingFolder, signing.getProperty("storeFile"))
            storePassword = signing.getProperty("password")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("password")
        }
        buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("release") }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The same schemas and fixtures as PhonePilot-Desktop. Update them there with "pnpm sync:mobile".
    sourceSets {
        getByName("main").resources.directories.add("$rootDir/protocol/schemas")
    }
    lint {
        warningsAsErrors = true
        // Sideloaded app: Google Play rules and "a newer version exists" are not errors here.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable")
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("protocolDir", "$rootDir/protocol")
    inputs.dir("$rootDir/protocol")
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.core.ktx)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.zxing)
    implementation(libs.json.schema)
    testImplementation(libs.junit)
}
