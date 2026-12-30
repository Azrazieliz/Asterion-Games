plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
val ciDebugKey = rootProject.file(".ci-signing/debug.keystore")
android {
    signingConfigs {
        getByName("debug") {
            if (ciDebugKey.isFile) {
                storeFile = ciDebugKey
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    namespace = "com.gamepilot"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.gamepilot"
        // ML Kit ships extra ABIs. Only advertise ABIs with a complete Control kernel.
        if (providers.environmentVariable("GAMES_NATIVE_PROFILE").orNull == "vulkan") {
            ndk.abiFilters += "arm64-v8a"
        }
        minSdk = 29
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 12
        versionName = "0.5.0-native"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

val kernelDir = layout.buildDirectory.dir("generated/asterion")
val kernelSource = rootProject.file("native/dependency.py")
val prepareGamesKernel by tasks.registering(Exec::class) {
    inputs.file(kernelSource)
    inputs.file(rootProject.file("native/vulkan.py"))
    inputs.property("profile", providers.environmentVariable("GAMES_NATIVE_PROFILE").orElse("qairt"))
    environment("PYTHONDONTWRITEBYTECODE", "1")
    outputs.dir(kernelDir)
    commandLine("python3", kernelSource.absolutePath, kernelDir.get().asFile.absolutePath)
}
android.sourceSets.named("main") {
    jniLibs.srcDir(kernelDir.map { it.dir("jniLibs") })
    assets.srcDir(kernelDir.map { it.dir("assets") })
}
tasks.named("preBuild").configure { dependsOn(prepareGamesKernel) }
