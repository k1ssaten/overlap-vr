plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.haor.overlap.pico"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 33 }
    flavorDimensions += "device"
    productFlavors {
        create("headset") { dimension = "device" }
        create("emulator") { dimension = "device" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

val pico = providers.gradleProperty("picoSdk").get()
val picoEmulator = providers.gradleProperty("picoEmulatorSdk").get()

dependencies {
    implementation(project(":core"))
    implementation(project(":logic"))
    implementation("androidx.compose.runtime:runtime:1.10.4")
    for (library in listOf(
        // The gaze provider returns Vector3 and Quat from the foundation library.
        "com.pico.spatial.foundation:foundation",
        "com.pico.spatial.ml:securemr",
        "com.pico.spatial.ml:readback",
        "com.pico.spatial.tracking:tracking",
    )) {
        add("headsetImplementation", "$library:$pico")
        add("emulatorImplementation", "$library:$picoEmulator")
    }
}
