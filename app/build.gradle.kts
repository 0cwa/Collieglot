import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.io.ByteArrayOutputStream
import java.nio.file.Files

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.ktlint)
  alias(libs.plugins.detekt)
}

val abiCodes = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86" to 3, "x86_64" to 4)
val defaultDevAbis = listOf("arm64-v8a", "x86_64")
val hardenedProfile = providers.gradleProperty("hardenedProfile").map { it == "true" }.getOrElse(false)
val collieglotProduction = providers.gradleProperty("collieglotProduction").map { it == "true" }.getOrElse(false)
// Production pairs with the public TrailBlazer APK. Development requires an explicit signer.
val trailBlazerReleaseSigner = "a515c03498bce8852b835544910b09ccc11a3abbed23e826e9c62c002680fe98"
val translationClientSigner =
  if (collieglotProduction) trailBlazerReleaseSigner
  else providers.gradleProperty("collieglotTranslationClientSignerSha256").getOrElse("")
fun buildConfigString(value: String) = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
if (collieglotProduction && !hardenedProfile) {
  throw GradleException("Collieglot production builds require -PhardenedProfile=true")
}

if (hardenedProfile) {
  tasks.withType<Test>().configureEach {
    workingDir = rootProject.projectDir
  }
}

android {
  namespace = "dev.davidv.translator"
  compileSdk = 36
  ndkVersion = "28.0.13004108"
  buildToolsVersion = "35.0.0"

  sourceSets {
    getByName("main") {
      aidl.srcDir("src/main/aidl")
      java.srcDir(layout.buildDirectory.dir("generated/source/uniffi/kotlin"))
    }
    getByName("androidTest") {
      assets {
        srcDirs("src/androidTest/assets")
      }
    }
    if (hardenedProfile) {
      getByName("test").java.srcDir("src/test/hardened/java")
    }
  }
  defaultConfig {
    applicationId = if (collieglotProduction) "org.collieglot.translator" else "dev.davidv.translator"
    minSdk = 23
    targetSdk = 36
    versionCode = if (collieglotProduction) 4 else 32
    versionName = if (collieglotProduction) "0.3.0" else "0.8.7"
    manifestPlaceholders["collieglotAppLabel"] = if (collieglotProduction) "@string/collieglot_name" else "@string/hardened_app_name"
    buildConfigField("String", "TRANSLATION_CLIENT_PACKAGE", buildConfigString("im.collie.app.trailblazer"))
    buildConfigField("String", "TRANSLATION_CLIENT_SIGNER_SHA256", buildConfigString(translationClientSigner))
    buildConfigField("String", "TRAILBLAZER_RELEASE_SIGNER_SHA256", buildConfigString(trailBlazerReleaseSigner))
    buildConfigField("boolean", "COLLIEGLOT_PRODUCTION", collieglotProduction.toString())

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    if (hardenedProfile) testProguardFiles("proguard-hardened-instrumentation.pro")
  }

  if (hardenedProfile) {
    flavorDimensions += "profile"
    productFlavors {
      create("hardened") {
        dimension = "profile"
        applicationId = if (collieglotProduction) "org.collieglot.translator" else "org.collieglot.translator.dev"
      }
    }
    // Legacy builds share jniLibs with this profile; do not package a stale converter.
    packaging.jniLibs.excludes += "**/libmodel_converter.so"
  }

  splits {
    abi {
      isEnable = true
      reset()
      val targetAbi = project.findProperty("targetAbi")?.toString()
      if (targetAbi != null) {
        include(targetAbi)
      } else {
        include(*defaultDevAbis.toTypedArray())
      }
      isUniversalApk = false
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      // when building in F-Droid CI, the `cargo` binary is not in path
      // so there's a prebuild step to modify this file and replace "cargo"
      // with the full path to cargo (/home/vagrant/.cargo/bin/..)
      // however, modifying this file leaves the repo in a dirty state
      // which means that the revision in `META-INF/version-control-info.textproto`
      // does not match with the _actual_ commit.
      // Disabling this until I figure out how to put `cargo` in PATH
      // in F-Droid CI
      vcsInfo {
        include = false
      }
      proguardFiles(
        getDefaultProguardFile("proguard-android-optimize.txt"),
        "proguard-rules.pro",
      )
      if (hardenedProfile) proguardFiles("proguard-hardened-contract.pro")
    }
    if (hardenedProfile) {
      create("releaseLike") {
        initWith(getByName("release"))
        signingConfig = signingConfigs.getByName("debug")
        matchingFallbacks += listOf("release")
        proguardFiles("proguard-hardened-test.pro")
      }
    }
  }
  if (hardenedProfile && translationClientSigner.matches(Regex("[A-Fa-f0-9]{64}"))) {
    buildTypes.forEach { buildType ->
      sourceSets.getByName(buildType.name).manifest.srcFile("src/translationProvider/AndroidManifest.xml")
    }
  }
  if (hardenedProfile) testBuildType = "releaseLike"
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  kotlinOptions {
    jvmTarget = "11"
  }
  buildFeatures {
    aidl = true
    compose = true
    buildConfig = true
  }

  androidResources {
    generateLocaleConfig = true
  }

  lint {
    // Translations are managed in Weblate and land incrementally, so partial
    // locales are expected; completeness is tracked there, not by the build.
    disable += "MissingTranslation"
    // minSdk is 23 and nothing at runtime catches an API 24+ call there until a user on old
    // Android hits it, so release builds refuse to ship one.
    fatal += "NewApi"
    // The pre-push hook gates on exactly what release builds refuse, without the other checks'
    // run time or their advisory errors.
    if (providers.gradleProperty("lintNewApiOnly").isPresent) {
      checkOnly += "NewApi"
    }
  }

  applicationVariants.all {
    outputs.all {
      val output = this as com.android.build.gradle.internal.api.ApkVariantOutputImpl
      val abi = output.getFilter(com.android.build.OutputFile.ABI)
      if (abi != null) {
        output.versionCodeOverride = defaultConfig.versionCode!! * 10 + (abiCodes[abi] ?: 0)
      }
    }
  }
}

abstract class GenerateShortcutsTask : DefaultTask() {
  @get:Input
  abstract val targetPackage: Property<String>

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @TaskAction
  fun generate() {
    val xmlDir = File(outputDir.get().asFile, "xml")
    xmlDir.mkdirs()
    File(xmlDir, "shortcuts.xml").writeText(
      """<?xml version="1.0" encoding="utf-8"?>
<shortcuts xmlns:android="http://schemas.android.com/apk/res/android">
  <shortcut
    android:shortcutId="live_camera"
    android:enabled="true"
    android:icon="@drawable/camera"
    android:shortcutShortLabel="@string/shortcut_live_camera_short"
    android:shortcutLongLabel="@string/shortcut_live_camera_long">
    <intent
      android:action="dev.davidv.translator.OPEN_LIVE_CAMERA"
      android:targetPackage="${targetPackage.get()}"
      android:targetClass="dev.davidv.translator.MainActivity" />
  </shortcut>
</shortcuts>
""",
    )
  }
}

androidComponents {
  onVariants { variant ->
    val capitalizedName = variant.name.replaceFirstChar { it.uppercase() }
    val generateShortcuts =
      tasks.register<GenerateShortcutsTask>("generate${capitalizedName}Shortcuts") {
        targetPackage.set(variant.applicationId)
      }
    variant.sources.res?.addGeneratedSourceDirectory(
      generateShortcuts,
      GenerateShortcutsTask::outputDir,
    )
  }
}

val bindingsRootDir = file("src/main/bindings")
val bindingsBindgenRootDir = file("bindings-bindgen")
val jniLibsRootDir = file("src/main/jniLibs")
val androidSdkRoot =
  System.getenv("ANDROID_SDK_ROOT")
    ?: System.getenv("ANDROID_HOME")
    ?: throw GradleException("ANDROID_SDK_ROOT or ANDROID_HOME must be set")
val ndk = "$androidSdkRoot/ndk/28.0.13004108"
val bindingsAndroidApi = 23

fun jniLibAbiDir(abi: String) = File(jniLibsRootDir, abi)

fun cmakePathRemapFlags(): String =
  listOf(
    "-ffile-prefix-map=${rootProject.projectDir.absolutePath}=.",
    "-fdebug-prefix-map=${rootProject.projectDir.absolutePath}=.",
  ).joinToString(" ")

fun cargoEncodedRustflags(abi: String? = null): String {
  val base =
    listOf(
      "--remap-path-prefix=${rootProject.projectDir.absolutePath}=.",
      "--remap-path-prefix=/home/vagrant/.cargo=/",
      "--remap-path-prefix=/usr/local/cargo=/",
    )
  if (abi == null) return base.joinToString("\u001f")
  val rtArch =
    when (abi) {
      "arm64-v8a" -> "aarch64-android"
      "armeabi-v7a" -> "arm-android"
      "x86" -> "i686-android"
      "x86_64" -> "x86_64-android"
      else -> error("Unknown abi $abi")
    }
  val rtLib = "$ndk/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/19/lib/linux/libclang_rt.builtins-$rtArch.a"
  return (
    base +
      listOf(
        "-C",
        "link-arg=-Wl,--threads=1",
        "-C",
        "link-arg=-Wl,--sort-section=name",
        "-C",
        "link-arg=-Wl,--sort-common",
        "-C",
        "link-arg=$rtLib",
      )
  ).joinToString("\u001f")
}

val abiToTaskSuffix =
  mapOf(
    "arm64-v8a" to "Aarch64",
    "armeabi-v7a" to "ArmeabiV7a",
    "x86_64" to "X86_64",
    "x86" to "X86",
  )

val abiToCargoTarget =
  mapOf(
    "arm64-v8a" to "arm64-v8a",
    "armeabi-v7a" to "armeabi-v7a",
    "x86_64" to "x86_64",
    "x86" to "x86",
  )

val cargoProfileArgs = listOf("--release")
// Keep default Cargo features (including "dictionary") enabled in hardened builds.
val bindingsFeatureArgs = emptyList<String>()
data class CargoTools(val rustc: Provider<String>, val cargo: Provider<String>, val ndk: Provider<String>)

fun cargoTools(root: File) = CargoTools(
  providers.exec { workingDir(root); commandLine("rustc", "--version", "--verbose") }.standardOutput.asText,
  providers.exec { workingDir(root); commandLine("cargo", "--version") }.standardOutput.asText,
  providers.exec { workingDir(root); commandLine("cargo", "ndk", "--version") }.standardOutput.asText,
)

val bindingsTools = cargoTools(bindingsRootDir)
// Cargo's checked-in relative paths need one stable native source location.
val nativePreparationRoot = layout.projectDirectory.dir("build/verified-native")
tasks.named<Delete>("clean") { delete(nativePreparationRoot) }
val nativePreparationManifest = rootProject.file("tooling/native/sources.json")
val prepareVerifiedNativeSources = tasks.register("prepareVerifiedNativeSources") {
  group = "build"
  description = "Materialize and verify the pinned native source trees"
  inputs.file(nativePreparationManifest)
  inputs.file(rootProject.file("tooling/native/prepare.py"))
  inputs.dir(rootProject.file("tooling/native/patches"))
  outputs.dir(nativePreparationRoot)
  // Check actual files on every invocation, including when Gradle considers the output current.
  outputs.upToDateWhen { false }
  doLast {
    listOf("translator", "slimt").forEach { name ->
      exec {
        workingDir = rootProject.projectDir
        commandLine("python3", rootProject.file("tooling/native/prepare.py"), nativePreparationManifest,
          name, nativePreparationRoot.dir(name).asFile)
      }
    }
  }
}
val converterRootDir = file("src/main/model-converter")
val converterTools = cargoTools(converterRootDir)
val bindgenTools = cargoTools(bindingsBindgenRootDir)

fun verifyCargoLock(root: File) {
  val output = ByteArrayOutputStream()
  exec {
    workingDir = root
    commandLine("cargo", "metadata", "--locked", "--format-version", "1")
    standardOutput = output
  }
  @Suppress("UNCHECKED_CAST")
  val metadata = JsonSlurper().parseText(output.toString(Charsets.UTF_8.name())) as Map<String, Any>
  @Suppress("UNCHECKED_CAST")
  val packages = metadata.getValue("packages") as List<Map<String, Any?>>
  val localDependencies = packages.filter { it["source"] == null && File(it["manifest_path"] as String).parentFile.canonicalFile != root.canonicalFile }
  val approved = if (root.canonicalFile == bindingsRootDir.canonicalFile) {
    val source = nativePreparationRoot.asFile
    val names = listOf("align", "core", "dictionary", "doc", "gpu", "live", "mucab", "ocr", "pdf", "raster", "render", "tracker", "translate", "transliterate", "tts")
    (names.associate { "translator-$it" to source.resolve("translator/crates/translator-$it/Cargo.toml").canonicalFile } +
      mapOf("translator" to source.resolve("translator/Cargo.toml").canonicalFile,
        "slimt-sys" to source.resolve("slimt/Cargo.toml").canonicalFile))
  } else emptyMap()
  check(localDependencies.size == approved.size && localDependencies.all {
    approved[it["name"] as String] == File(it["manifest_path"] as String).canonicalFile
  } && localDependencies.map { it["name"] }.toSet().size == approved.size) {
    "Cargo local dependencies do not match the approved source manifest"
  }
}

// Cargo merges configuration from every ancestor and CARGO_HOME. Do not let
// an untracked machine configuration change the graph or compiler in builds.
val checkCargoEnvironment = tasks.register("checkCargoEnvironment") {
  doLast {
    val cargoHomeValue = System.getenv("CARGO_HOME")
    check(cargoHomeValue == null || (cargoHomeValue.isNotBlank() && File(cargoHomeValue).isAbsolute)) {
      "CARGO_HOME must be a nonempty absolute path"
    }
    val cargoHome = if (cargoHomeValue != null) {
      File(cargoHomeValue)
    } else {
      val home = File(System.getenv("HOME") ?: error("HOME is required"))
      check(home.isAbsolute) { "HOME must be an absolute path" }
      home.resolve(".cargo")
    }
    val roots = listOf(bindingsRootDir, converterRootDir, bindingsBindgenRootDir)
    val allowed = roots.take(2).map { it.resolve(".cargo/config.toml").absoluteFile.normalize() }.toSet()
    val allowedResolved = roots.take(2).map { it.resolve(".cargo/config.toml").canonicalFile }.toSet()
    val directories = roots.flatMap { root -> generateSequence(root) { it.parentFile }.toList() }
      .map { it.resolve(".cargo") } + cargoHome
    directories.distinct().forEach { directory ->
      listOf("config", "config.toml").forEach { name ->
        val config = directory.resolve(name)
        val permitted = config.absoluteFile.normalize() in allowed &&
          config.canonicalFile in allowedResolved &&
          !Files.isSymbolicLink(config.toPath()) && !Files.isSymbolicLink(directory.toPath())
        check(permitted || !config.exists()) { "Uncontrolled Cargo configuration: $config" }
      }
    }
    val forbiddenEnv = System.getenv().keys.filter {
      (it.startsWith("CARGO_") && it != "CARGO_HOME") ||
        listOf("CC_", "CXX_", "AR_", "CFLAGS_", "CXXFLAGS_", "CXXSTDLIB_", "CRATE_CC_", "CMAKE_", "PKG_CONFIG_", "BINDGEN_EXTRA_CLANG_ARGS_", "HOST_", "TARGET_").any(it::startsWith) || it in setOf(
        "RUSTFLAGS", "RUSTC", "RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER",
        "CC", "CXX", "AR", "AS", "CFLAGS", "CXXFLAGS", "CXXSTDLIB", "LDFLAGS", "CMAKE", "CMAKE_TOOLCHAIN_FILE",
        "CPATH", "CPLUS_INCLUDE_PATH", "C_INCLUDE_PATH", "OBJC_INCLUDE_PATH", "LIBRARY_PATH", "BINDGEN_EXTRA_CLANG_ARGS",
        "LIBCLANG_PATH", "CLANG_PATH", "LD_LIBRARY_PATH", "LD_PRELOAD", "RUSTC_BOOTSTRAP", "RUSTDOCFLAGS",
        "CCC_OVERRIDE_OPTIONS", "HOST_CFLAGS", "TARGET_CFLAGS", "HOST_CXXFLAGS", "TARGET_CXXFLAGS",
        "HOST_CC", "TARGET_CC", "HOST_CXX", "TARGET_CXX", "HOST_AR", "TARGET_AR",
      )
    }
    check(forbiddenEnv.isEmpty()) { "Uncontrolled Cargo environment: ${forbiddenEnv.sorted()}" }
    listOf(bindingsTools, converterTools, bindgenTools).forEach { tools ->
      check(tools.rustc.get().startsWith("rustc 1.88.0 ")) { "Rust 1.88.0 is required" }
      check(tools.cargo.get().startsWith("cargo 1.88.0 ")) { "Cargo 1.88.0 is required" }
      check(tools.ndk.get().trim() == "cargo-ndk 4.1.2") { "cargo-ndk 4.1.2 is required" }
    }
  }
}

val abiToBindingsTask =
  abiToCargoTarget.mapValues { (abi, cargoTarget) ->
    val taskSuffix = abiToTaskSuffix.getValue(abi)
    tasks.register("buildBindings$taskSuffix") {
      group = "build"
      dependsOn(checkCargoEnvironment, prepareVerifiedNativeSources)
      description = "Build Rust bindings library for $abi"
      inputs.file(bindingsRootDir.resolve("Cargo.toml"))
      inputs.file(bindingsRootDir.resolve("Cargo.lock"))
      inputs.file(bindingsRootDir.resolve(".cargo/config.toml"))
      inputs.dir(bindingsRootDir.resolve("src"))
      inputs.dir(nativePreparationRoot)

      inputs.property("cargoTarget", cargoTarget)
      inputs.property("rustcVersion", bindingsTools.rustc)
      inputs.property("cargoVersion", bindingsTools.cargo)
      inputs.property("cargoNdkVersion", bindingsTools.ndk)
      inputs.property("androidApi", bindingsAndroidApi)
      inputs.property("androidNdkRoot", ndk)
      inputs.property("cargoEncodedRustflags", cargoEncodedRustflags(abi))
      inputs.property("cargoProfile", "release")
      inputs.property("cargoFeatureArgs", bindingsFeatureArgs)
      outputs.file(File(jniLibAbiDir(abi), "libbindings.so"))
      outputs.file(File(jniLibAbiDir(abi), "libc++_shared.so"))

      doLast {
        // cargo-ndk invokes cargo metadata before forwarding build arguments.
        // Check the lock first so that metadata cannot silently update it.
        verifyCargoLock(bindingsRootDir)
        exec {
          workingDir = bindingsRootDir
          environment("ANDROID_NDK_ROOT", ndk)
          environment("ANDROID_NDK_HOME", ndk)
          environment("CARGO_ENCODED_RUSTFLAGS", cargoEncodedRustflags(abi))
          // CMake cross-compile contract for slimt-sys: parent build owns
          // toolchain selection, the -sys crate just forwards these.
          environment(
            "CMAKE_TOOLCHAIN_FILE",
            File(ndk, "build/cmake/android.toolchain.cmake").absolutePath,
          )
          environment("ANDROID_ABI", abi)
          environment("ANDROID_PLATFORM", "android-$bindingsAndroidApi")
          environment("CMAKE_GENERATOR", "Ninja")
          commandLine(
            "cargo",
            "ndk",
            "build",
            "--lib",
            "--locked",
            "--target",
            cargoTarget,
            *cargoProfileArgs.toTypedArray(),
            *bindingsFeatureArgs.toTypedArray(),
            "--platform",
            bindingsAndroidApi.toString(),
            "--link-libcxx-shared",
            "--output-dir",
            "../jniLibs",
          )
        }
      }
    }
  }

tasks.register("buildBindingsAll") {
  group = "build"
  description = "Build Rust bindings library for all architectures"
  dependsOn(abiToBindingsTask.values.toList())
}

// Separate cdylib for the on-device ONNX->MNN migration converter. It links the
// MNN converter (full protobuf), which cannot share a binary with slimt's
// sentencepiece (protobuf-lite), so it must NOT be part of libbindings.so.
val abiToConverterTask =
  abiToCargoTarget.mapValues { (abi, cargoTarget) ->
    val taskSuffix = abiToTaskSuffix.getValue(abi)
    tasks.register("buildModelConverter$taskSuffix") {
      group = "build"
      description = "Build the ONNX->MNN converter library for $abi"
      dependsOn(checkCargoEnvironment)
      inputs.file(converterRootDir.resolve("Cargo.toml"))
      inputs.file(converterRootDir.resolve("Cargo.lock"))
      inputs.file(converterRootDir.resolve(".cargo/config.toml"))
      inputs.dir(converterRootDir.resolve("src"))

      inputs.property("cargoTarget", cargoTarget)
      inputs.property("rustcVersion", converterTools.rustc)
      inputs.property("cargoVersion", converterTools.cargo)
      inputs.property("cargoNdkVersion", converterTools.ndk)
      inputs.property("androidApi", bindingsAndroidApi)
      inputs.property("androidNdkRoot", ndk)
      inputs.property("cargoEncodedRustflags", cargoEncodedRustflags(abi))
      inputs.property("cargoProfile", "release")
      // libc++_shared.so is produced/owned by the bindings task; this task only
      // owns its own .so to avoid overlapping gradle outputs.
      outputs.file(File(jniLibAbiDir(abi), "libmodel_converter.so"))

      doLast {
        verifyCargoLock(converterRootDir)
        val converterOutput = layout.buildDirectory.dir("native-converter/$abi").get().asFile
        check(!converterOutput.exists() || converterOutput.deleteRecursively()) {
          "Could not clear converter staging directory: $converterOutput"
        }
        exec {
          workingDir = converterRootDir
          environment("ANDROID_NDK_ROOT", ndk)
          environment("ANDROID_NDK_HOME", ndk)
          environment("CARGO_ENCODED_RUSTFLAGS", cargoEncodedRustflags(abi))
          environment(
            "CMAKE_TOOLCHAIN_FILE",
            File(ndk, "build/cmake/android.toolchain.cmake").absolutePath,
          )
          environment("ANDROID_ABI", abi)
          environment("ANDROID_PLATFORM", "android-$bindingsAndroidApi")
          environment("CMAKE_GENERATOR", "Ninja")
          commandLine(
            "cargo",
            "ndk",
            "build",
            "--lib",
            "--locked",
            "--target",
            cargoTarget,
            *cargoProfileArgs.toTypedArray(),
            "--platform",
            bindingsAndroidApi.toString(),
            "--link-libcxx-shared",
            "--output-dir",
            converterOutput.absolutePath,
          )
        }
        val converterLibrary = File(converterOutput, "$abi/libmodel_converter.so")
        check(converterLibrary.isFile) { "Cargo did not produce $converterLibrary" }
        copy {
          from(converterLibrary)
          into(jniLibAbiDir(abi))
        }
      }
    }
  }

tasks.register("buildModelConverterAll") {
  group = "build"
  description = "Build the ONNX->MNN converter library for all architectures"
  dependsOn(abiToConverterTask.values.toList())
}

val targetAbi = project.findProperty("targetAbi")?.toString()
val selectedAbis =
  if (targetAbi != null) {
    listOf(targetAbi)
  } else {
    defaultDevAbis
  }
val bindingsTasks = selectedAbis.mapNotNull { abiToBindingsTask[it] }
val converterTasks = selectedAbis.mapNotNull { abiToConverterTask[it] }

val bindgenHostBinary = File(bindingsBindgenRootDir, "target/release/uniffi-bindgen")

val buildUniffiBindgen =
  tasks.register("buildUniffiBindgen", Exec::class) {
    group = "build"
    description = "Build the host uniffi-bindgen binary"
    dependsOn(checkCargoEnvironment)
    workingDir = bindingsBindgenRootDir
    inputs.file(bindingsBindgenRootDir.resolve("Cargo.toml"))
    inputs.file(bindingsBindgenRootDir.resolve("Cargo.lock"))
    inputs.property("rustcVersion", bindgenTools.rustc)
    inputs.property("cargoVersion", bindgenTools.cargo)
    inputs.dir(bindingsBindgenRootDir.resolve("src"))
    outputs.file(bindgenHostBinary)
    doFirst { verifyCargoLock(bindingsBindgenRootDir) }
    commandLine("cargo", "build", "--release", "--locked")
  }

val generatedBindingsDir = layout.buildDirectory.dir("generated/source/uniffi/kotlin")

val bindgenSourceAbi = selectedAbis.first()
val bindgenSourceLib = File(jniLibAbiDir(bindgenSourceAbi), "libbindings.so")

val generateUniffiBindings =
  tasks.register("generateUniffiBindings", Exec::class) {
    group = "build"
    description = "Generate Kotlin bindings from the compiled libbindings.so"
    dependsOn(buildUniffiBindgen)
    dependsOn(abiToBindingsTask.getValue(bindgenSourceAbi))
    workingDir = bindingsRootDir
    inputs.file(bindgenHostBinary)
    inputs.file(bindgenSourceLib)
    inputs.file(bindingsRootDir.resolve("uniffi.toml"))
    outputs.dir(generatedBindingsDir)
    doFirst {
      val outDir = generatedBindingsDir.get().asFile
      outDir.deleteRecursively()
      outDir.mkdirs()
    }
    commandLine(
      bindgenHostBinary.absolutePath,
      "generate",
      bindgenSourceLib.absolutePath,
      "--language",
      "kotlin",
      "--out-dir",
      generatedBindingsDir.get().asFile.absolutePath,
      "--no-format",
      "--metadata-no-deps",
    )
  }

tasks.named("preBuild") {
  dependsOn(bindingsTasks)
  if (!hardenedProfile) dependsOn(converterTasks)
  dependsOn(generateUniffiBindings)
}

dependencies {

  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.appcompat)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.lifecycle.process)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.activity.compose)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.ui)
  implementation(libs.androidx.ui.graphics)
  implementation(libs.androidx.ui.tooling.preview)
  implementation(libs.androidx.material3)
  implementation(libs.material)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.exifinterface)
  if (hardenedProfile) {
    androidTestImplementation(libs.androidx.uiautomator)
  } else {
    implementation(libs.androidx.uiautomator)
  }
  testImplementation(libs.junit)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.ui.test.junit4)
  debugImplementation(libs.androidx.ui.tooling)
  debugImplementation(libs.androidx.ui.test.manifest)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.serialization.json.v162)
  implementation("com.github.yalantis:ucrop:2.2.11")
  implementation("net.java.dev.jna:jna:5.14.0@aar")
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)
  detektPlugins(project(":detekt-rules"))
}

ktlint {
  android.set(true)
  ignoreFailures.set(false)
  reporters {
    reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.PLAIN)
    reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.CHECKSTYLE)
  }
  filter {
    exclude { it.file.path.contains("generated/") }
  }
}

detekt {
  toolVersion = "1.23.4"
  config.setFrom(file("$projectDir/detekt-config.yml"))
  buildUponDefaultConfig = true
  allRules = false
}

tasks.register<io.gitlab.arturbosch.detekt.Detekt>("detektHardcodedStrings") {
  description = "Fails the build on any hardcoded user-facing string (NoHardcodedUiString)."
  group = "verification"
  buildUponDefaultConfig = false
  config.setFrom(file("$projectDir/detekt-hardcoded-strings.yml"))
  setSource(files("src/main/java"))
  include("**/*.kt")
  reports {
    html.required.set(false)
    xml.required.set(false)
    txt.required.set(false)
    sarif.required.set(false)
    md.required.set(false)
  }
}

tasks.register("lintAll") {
  dependsOn("ktlintCheck", "detekt", "detektHardcodedStrings")
  description = "Run all lint checks (ktlint and detekt)"
  group = "verification"
}

tasks.register("formatAll") {
  dependsOn("ktlintFormat")
  description = "Format all code using ktlint"
  group = "formatting"
}
