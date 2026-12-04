plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

// Lives next to eve-standing inside the RayNeo spatial-sdk tree (needs :xrspatial and vendor/rayneo-sdk-1.1.2).
val rayneoSdk = rootProject.file("vendor/rayneo-sdk-1.1.2")

android {
    namespace = "com.vintos.eve.rayneo"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.vintos.eve.turnaround"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    packaging { jniLibs.useLegacyPackaging = true }
    androidResources { noCompress += "png" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":xrspatial"))
    implementation(files(rayneoSdk.resolve("RayNeoSDK-client.aar"), rayneoSdk.resolve("RayNeoOpenXRLoader.aar")))
}
