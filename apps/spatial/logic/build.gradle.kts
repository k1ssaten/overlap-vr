plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies { implementation(project(":core")) }

// The tests are plain programs, so that they need no library.
val checks by
    tasks.registering(JavaExec::class) {
        classpath = sourceSets["test"].runtimeClasspath
        mainClass = "io.github.haor.overlap.LogicChecksKt"
        enableAssertions = true
    }

tasks.named("check") { dependsOn(checks) }
