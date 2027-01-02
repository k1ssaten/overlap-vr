plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val updateRepo = providers.gradleProperty("overlap.updateRepo").orNull.orEmpty()
require(updateRepo.isEmpty() || updateRepo.matches(Regex("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+"))) {
    "Expected update repository OWNER/REPO"
}

val pico = "6.3.4"

// The PICO emulator runs an older system and needs the SDK of that time.
val picoEmulator = "6.1.9"

android {
    namespace = "io.github.haor.overlap"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "io.github.haor.overlap"
        buildConfigField("String", "UPDATE_URL", "\"\"")
        minSdk = 33
        targetSdk = 35
        versionCode = 42
        versionName = "1.0.0"
        ndk { abiFilters.add("arm64-v8a") }
    }
    signingConfigs {
        // A key of your own: -Poverlap.keystore=FILE, with the usual names and passwords of a debug key.
        providers.gradleProperty("overlap.keystore").orNull?.let {
            create("own") {
                storeFile = file(it)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    buildTypes {
        all { signingConfigs.findByName("own")?.let { signingConfig = it } }
        release {
            // A shrunk package has never run on a real headset with cameras and NPU, so this build does not shrink.
            isMinifyEnabled = false
        }
    }
    flavorDimensions += "device"
    productFlavors {
        create("headset") {
            dimension = "device"
            if (updateRepo.isNotEmpty()) {
                val url = "https://github.com/$updateRepo/releases/latest/download/"
                buildConfigField("String", "UPDATE_URL", "\"$url\"")
            }
        }
        create("emulator") {
            dimension = "device"
            applicationIdSuffix = ".emulator"
        }
    }
    if (updateRepo.isNotEmpty())
        sourceSets.getByName("headset").manifest.srcFile("src/updates/AndroidManifest.xml")
    // Networks that were compiled for one chip: -Poverlap.compiled=DIR, see docs/development/headsets.md.
    providers.gradleProperty("overlap.compiled").orNull?.let {
        sourceSets.getByName("headset").assets.srcDir(file("$it/assets"))
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "tflite" }
}

dependencies {
    implementation(project(":core"))
    implementation("com.pico.spatial.ml:securemr:$pico")
    implementation("com.pico.spatial.ml:readback:$pico")
    implementation("com.pico.spatial.core:core:$pico")
    implementation("com.pico.spatial.ui:platform:$pico")
    implementation("com.pico.spatial.ui:foundation:$pico")
    implementation("com.pico.spatial.ui:design:$pico")
    implementation("com.pico.spatial.tracking:tracking:$pico")
    implementation("com.pico.spatial.sense:sense:$pico")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.4.0")
}

configurations.configureEach {
    // PICO ships its own build of these parts of Compose under the same class names.
    exclude("androidx.compose.ui", "ui")
    exclude("androidx.compose.ui", "ui-graphics")
    exclude("androidx.compose.ui", "ui-text")
    exclude("androidx.compose.foundation", "foundation")
    if (name.startsWith("emulator")) {
        resolutionStrategy.eachDependency {
            if (requested.group.startsWith("com.pico.spatial") && requested.version == pico) useVersion(picoEmulator)
        }
    }
}

// The app tests are main functions. Run each in a fresh JVM with the emulator test classpath.
val appChecks = listOf("ScreenChecks", "VisitChecks", "LensChecks", "RecoveryChecks").map { suite ->
    tasks.register<JavaExec>("run$suite") {
        classpath = tasks.named<Test>("testEmulatorDebugUnitTest").get().classpath
        mainClass.set("${android.namespace}.${suite}Kt")
        workingDir(rootDir)
        enableAssertions = true
        maxHeapSize = "1200m"
    }
}

val checks by tasks.registering {
    group = "verification"
    description = "Run the headset app checks on the JVM."
    dependsOn(appChecks)
}

tasks.named("check") { dependsOn(checks) }
