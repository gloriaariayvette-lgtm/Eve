plugins { kotlin("jvm") version "2.0.21" }

// Pure Kotlin: no Android imports, so the glasses apps (air3, eve-turnaround) and the house can all
// use the same model, commands and rules. org.json is built into Android; on the JVM it is test-only.
// Bytecode for Java 17, matching the glasses apps, built with whatever JDK is installed.
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
