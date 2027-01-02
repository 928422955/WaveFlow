plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val nativeDir = rootProject.file("native")
val emulatorOnly = providers.gradleProperty("emulatorOnly").orNull == "true"
val benchmarkRun = providers.gradleProperty("benchmarkRun").orNull == "true"
val debugAbis = if (emulatorOnly) { listOf("x86_64") } else { listOf("x86_64", "arm64-v8a") }
val releaseVersion = providers.gradleProperty("releaseVersion").orNull
val previewCode = providers.gradleProperty("previewCode").orElse("1").get().toInt()
require(previewCode in 1..2_100_000_000)
val bridge = layout.buildDirectory.dir("generated/bridge")
val nativeInputs = files(
    fileTree(nativeDir) { include("Cargo.toml", "Cargo.lock", "src/**") },
    rootProject.file("../../crates/waveflow-core/src/sources.rs"),
    fileTree(rootProject.file("../../crates/waveflow-core/src/sources")) { include("**/*.rs") },
    fileTree(rootProject.file("../../crates/waveflow-core/src/fnos")) { include("**/*.rs") },
)
abstract class NativeGenerator : Exec() {
    @get:OutputDirectory
    abstract val destination: DirectoryProperty
}

val buildBridge = tasks.register<NativeGenerator>("buildBridge") {
    workingDir(nativeDir)
    inputs.files(nativeInputs)
    inputs.property("debugAbis", debugAbis)
    destination.set(bridge.map { it.dir("jniLibs") })
    commandLine(
        "cargo", "ndk", "--platform", "29", *debugAbis.flatMap { listOf("-t", it) }.toTypedArray(),
        "-o", destination.get().asFile, "build", "--locked", "--lib",
    )
}
val buildOptimizedBridge = tasks.register<NativeGenerator>("buildOptimizedBridge") {
    workingDir(nativeDir)
    inputs.files(nativeInputs)
    destination.set(bridge.map { it.dir("releaseJniLibs") })
    commandLine(
        "cargo", "ndk", "--platform", "29", "-t", "x86_64", "-t", "arm64-v8a",
        "-o", destination.get().asFile, "build", "--locked", "--lib", "--release",
    )
}
val generateBindings = tasks.register<NativeGenerator>("generateBindings") {
    dependsOn(buildBridge)
    workingDir(nativeDir)
    val library = bridge.map { it.file("jniLibs/x86_64/libwaveflow_mobile.so") }
    inputs.files(nativeInputs)
    inputs.file(library)
    destination.set(bridge.map { it.dir("kotlin") })
    commandLine(
        "cargo", "run", "--locked", "--features", "bindings", "--bin", "bindings", "--",
        "generate", "--library", library.get().asFile, "--language", "kotlin",
        "--out-dir", destination.get().asFile, "--no-format",
    )
}

android {
    namespace = "dev.waveflow.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.waveflow.android"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (benchmarkRun) {
        testBuildType = "benchmark"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            ndk.abiFilters += debugAbis
        }
        if (benchmarkRun) {
            create("benchmark") {
                initWith(getByName("debug"))
                applicationIdSuffix = ".benchmark"
                isDebuggable = false
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += "release"
            }
        }
        release {
            ndk.abiFilters += "arm64-v8a"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("preview") {
            initWith(getByName("release"))
            applicationIdSuffix = ".preview"
            manifestPlaceholders["appLabel"] = if (releaseVersion == null) { "WaveFlow Preview" } else { "WaveFlow" }
            if (releaseVersion == null) {
                versionNameSuffix = "-preview.$previewCode"
            }
            matchingFallbacks += "release"
            ndk.abiFilters += "x86_64"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("preview")) { variant ->
    variant.outputs.forEach { output ->
        output.versionCode.set(previewCode)
        if (releaseVersion != null) {
            output.versionName.set(releaseVersion)
        }
    }
}

androidComponents.onVariants { variant ->
    val nativeBuild = if (variant.buildType == "debug" || variant.buildType == "benchmark") { buildBridge } else { buildOptimizedBridge }
    variant.sources.jniLibs?.addGeneratedSourceDirectory(nativeBuild, NativeGenerator::destination)
    variant.sources.kotlin?.addGeneratedSourceDirectory(generateBindings, NativeGenerator::destination)
}

dependencies {
    implementation(project(":core:offline"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material)
    implementation(libs.compose.animation)
    implementation(libs.lottie.compose)
    implementation(libs.activity.compose)
    implementation(libs.libmpv)
    implementation(libs.okhttp)
    implementation(libs.work)
    implementation(libs.sqlite.bundled)
    implementation(libs.jna) {
        artifact { type = "aar" }
    }
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.test)
    debugImplementation(libs.compose.manifest)
    androidTestImplementation(libs.android.runner)
    androidTestImplementation(libs.espresso)
    androidTestImplementation(libs.mockwebserver)
}
