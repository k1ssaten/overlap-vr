plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// The tests are plain programs, so that they need no library.
val checks by
    tasks.registering(JavaExec::class) {
        classpath = sourceSets["test"].runtimeClasspath
        mainClass = "io.github.haor.overlap.core.ChecksKt"
        enableAssertions = true
    }

tasks.named("check") { dependsOn(checks) }

// The order checks can also run on their own, without the geometry simulations.
val orderChecks by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Explore camera and room callback orders."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "io.github.haor.overlap.core.OrderChecksKt"
}

checks.configure { dependsOn(orderChecks) }
