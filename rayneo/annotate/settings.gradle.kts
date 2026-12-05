// Standalone so the shared annotation layer builds and tests on any JVM, no Android SDK needed.
rootProject.name = "eve-annotate"
dependencyResolutionManagement { repositories { mavenCentral() } }
pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
