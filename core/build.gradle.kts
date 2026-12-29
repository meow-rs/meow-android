import com.android.build.api.variant.LibraryAndroidComponentsExtension
import java.io.File
import java.net.URI
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.library")
    id("com.google.devtools.ksp")
    id("org.mozilla.rust-android-gradle.rust-android")
    kotlin("android")
    id("kotlin-parcelize")
    alias(libs.plugins.kotlin.serialization)
}

setupCore()

val allAbis = mapOf("arm" to "armeabi-v7a", "arm64" to "arm64-v8a", "x86" to "x86", "x86_64" to "x86_64")
val targetAbi = findProperty("TARGET_ABI")?.toString()

// GeoX databases bundled as APK assets. Seeded into the engine home dir
// by MeowInstance.copyGeoxAssets() on each start so the engine never
// needs to reach the network for these — meow-rs's pre-VPN auto-fetch is
// flaky on censored / metered links (github.com:443 can take 15s+ to
// TCP-connect from CN cellular, with no timeout in the library path).
//
// Only the two meow-rs actually consumes are bundled: country.mmdb (the
// GEOIP DB, required when any GEOIP rule fires) and GeoLite2-ASN.mmdb
// (GEOIP-ASN rules). meow-rs requires geosite in `.mrs` format which
// MetaCubeX does not publish as a release asset, so geosite is omitted —
// any user config with GEOSITE rules will need to ship its own .mrs file.
//
// Downloaded at build time via jsdelivr CDN (more reliable than
// github.com from CN) and cached under build/ to keep multi-MB binaries
// out of git. Wired via AGP's `addGeneratedSourceDirectory` so every
// assets consumer (merge, lint, package) picks up the dependency.
abstract class DownloadGeoxAssets : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val base = "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release"
        val files = mapOf(
            "country.mmdb" to "$base/country.mmdb",
            "GeoLite2-ASN.mmdb" to "$base/GeoLite2-ASN.mmdb",
        )
        val dir = outputDir.get().asFile.resolve("geox")
        dir.mkdirs()
        // Prune stale files from a previous task run with a different
        // `files` map, so they don't sneak into the APK as dead weight.
        dir.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.name !in files) {
                logger.lifecycle("downloadGeoxAssets: pruning stale ${existing.name}")
                existing.delete()
            }
        }
        files.forEach { (name, url) ->
            val target = dir.resolve(name)
            if (target.exists() && target.length() > 0) return@forEach
            logger.lifecycle("downloadGeoxAssets: $url -> $target")
            URI(url).toURL().openStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }
}

val downloadGeoxAssets = tasks.register<DownloadGeoxAssets>("downloadGeoxAssets")

android {
    namespace = "io.github.madeye.meow.core"

    defaultConfig {
        consumerProguardFiles("proguard-rules.pro")

        ksp {
            arg("room.incremental", "true")
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    sourceSets.getByName("androidTest") {
        assets.setSrcDirs(assets.srcDirs + files("$projectDir/schemas"))
    }

    buildFeatures.aidl = true
}

// Register the download output as a generated assets source for every
// variant. AGP wires up the task dependency for merge / lint / package
// consumers so we don't need a separate `whenTaskAdded` hook.
extensions.getByType(LibraryAndroidComponentsExtension::class.java).onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(
        downloadGeoxAssets,
        DownloadGeoxAssets::outputDir,
    )
}

cargo {
    module = "src/main/rust/meow-android-ffi"
    libname = "meow_android_ffi"
    targets = if (targetAbi != null) listOf(targetAbi) else listOf("arm", "arm64", "x86", "x86_64")
    profile = findProperty("CARGO_PROFILE")?.toString() ?: currentFlavor
    exec = { spec, toolchain ->
        run {
            try {
                Runtime.getRuntime().exec(arrayOf("python3", "-V"))
                spec.environment("RUST_ANDROID_GRADLE_PYTHON_COMMAND", "python3")
            } catch (e: java.io.IOException) {
                try {
                    Runtime.getRuntime().exec(arrayOf("python", "-V"))
                    spec.environment("RUST_ANDROID_GRADLE_PYTHON_COMMAND", "python")
                } catch (e: java.io.IOException) {
                    throw GradleException("Python not found. Install Python to compile this project.")
                }
            }
            spec.environment("RUST_ANDROID_GRADLE_CC_LINK_ARG", "-Wl,-z,max-page-size=16384")
            // boring-sys (meow-transport `boring-tls`) drives its own cmake
            // build of BoringSSL. Left to its own devices it passes
            // -DCMAKE_C_COMPILER=$CC alongside the NDK toolchain file; the
            // modern NDK toolchain overrides the compiler in the cache, so the
            // second configure pass (crypto after ssl) sees a "changed"
            // compiler, wipes the cache mid-run and falls back to Apple host
            // flags (-arch/-isysroot) that android-clang rejects. Providing
            // CMAKE_TOOLCHAIN_FILE_<target> makes both boring-sys and the
            // `cmake` crate defer entirely to the toolchain file — but then
            // nothing sets ANDROID_ABI, so point at generated per-target
            // wrappers that set the ABI and include the real NDK toolchain.
            spec.environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
            val ndkToolchainFile = android.ndkDirectory.resolve("build/cmake/android.toolchain.cmake")
            val cmakeMinSdk = android.defaultConfig.minSdk ?: 21
            mapOf(
                "armv7-linux-androideabi" to "armeabi-v7a",
                "aarch64-linux-android" to "arm64-v8a",
                "i686-linux-android" to "x86",
                "x86_64-linux-android" to "x86_64",
            ).forEach { (triple, cmakeAbi) ->
                val wrapper = layout.buildDirectory.file("cmakeToolchains/$triple.cmake").get().asFile
                wrapper.parentFile.mkdirs()
                // invariantSeparatorsPath: CMake parses "\U" etc. as
                // escapes — a backslashed Windows absolutePath is a
                // syntax error on a fresh configure.
                wrapper.writeText(
                    """
                    set(ANDROID_ABI $cmakeAbi)
                    set(ANDROID_PLATFORM android-$cmakeMinSdk)
                    include("${ndkToolchainFile.invariantSeparatorsPath}")
                    """.trimIndent() + "\n"
                )
                spec.environment("CMAKE_TOOLCHAIN_FILE_$triple", wrapper.absolutePath)
            }
            // NDK r30's sysroot <sys/cdefs.h> rejects unversioned target
            // triples ("Unversioned target triples are not supported!").
            // bindgen (boring-sys, lwip) derives an unversioned
            // `--target=aarch64-linux-android` from the Cargo target, so
            // hand it the API-level-suffixed clang triple explicitly. An
            // explicit --target in the clang args wins inside bindgen.
            // Note the clang triple for 32-bit ARM is armv7a, not armv7.
            val ndkSysroot = android.ndkDirectory.resolve("toolchains/llvm/prebuilt")
                .listFiles { f -> f.isDirectory }!!.first().resolve("sysroot").invariantSeparatorsPath
            mapOf(
                "armv7-linux-androideabi" to "armv7a-linux-androideabi",
                "aarch64-linux-android" to "aarch64-linux-android",
                "i686-linux-android" to "i686-linux-android",
                "x86_64-linux-android" to "x86_64-linux-android",
            ).forEach { (rustTriple, clangTriple) ->
                val triple = rustTriple.replace('-', '_')
                // lwip's arch/cc_others.h only sets LWIP_ERRNO_STDINCLUDE for
                // plain Linux, so on Android it falls back to
                // `#include LWIP_ERRNO_INCLUDE` (= <errno.h>). With NDK r30
                // <errno.h> is already pulled in earlier, so `errno` is a
                // macro and that include expands to `<(*__errno()).h>`.
                // Opt in to the plain `#include <errno.h>` path instead.
                val lwipErrno = "-DLWIP_ERRNO_STDINCLUDE=1"
                spec.environment("CFLAGS_$triple", lwipErrno)
                // lwip's build.rs gives bindgen no sysroot, so once --target
                // is explicit clang would fall back to the host /usr/include.
                spec.environment(
                    "BINDGEN_EXTRA_CLANG_ARGS_$triple",
                    "--target=$clangTriple$cmakeMinSdk --sysroot=$ndkSysroot $lwipErrno",
                )
            }
            // boring-sys defaults to `cargo:rustc-link-lib=c++` on Android,
            // which the NDK resolves to libc++_shared.so — a library the APK
            // doesn't package, so MeowCore's System.loadLibrary dlopen-fails
            // at runtime. Link the static libc++ instead (BoringSSL builds
            // with -fno-exceptions/-fno-rtti, so libc++_static suffices).
            // (Plain lib name, not `static=`: rustc verifies `static=` archives
            // against the declaring crate's own -L paths and fails; a plain
            // -lc++_static is resolved by the NDK clang driver, which only
            // ships the static archive under that name.)
            spec.environment("BORING_BSSL_RUST_CPPLIB", "c++_static")
            // Homebrew CMake 4.x mis-configures the NDK toolchain (Apple host
            // -arch/-isysroot flags leak into the android-clang try-compile).
            // Prefer the SDK-bundled CMake 3.x; the `cmake` crate honors $CMAKE.
            android.sdkDirectory.resolve("cmake").listFiles()
                // bin/cmake on POSIX, bin/cmake.exe on Windows — the
                // plain name never exists there, so check both.
                ?.filter { dir ->
                    dir.name.startsWith("3.") &&
                        listOf("bin/cmake", "bin/cmake.exe").any { dir.resolve(it).exists() }
                }
                ?.maxByOrNull { it.name }
                ?.let { cmakeDir ->
                    listOf("bin/cmake", "bin/cmake.exe")
                        .map { cmakeDir.resolve(it) }
                        .first { it.exists() }
                        .let { spec.environment("CMAKE", it.absolutePath) }
                    // Fresh configures on Windows: the `cmake` crate passes no
                    // -G, so cmake defaults to the Visual Studio generator and
                    // dies in VCTargetsPath detection before the NDK toolchain
                    // file can apply. The SDK cmake bundle ships ninja.exe —
                    // pin the generator and put its bin dir on PATH.
                    val ninja = cmakeDir.resolve("bin/ninja.exe")
                    if (System.getProperty("os.name").startsWith("Windows") && ninja.exists()) {
                        spec.environment("CMAKE_GENERATOR", "Ninja")
                        spec.environment(
                            "PATH",
                            "${cmakeDir.resolve("bin").absolutePath}${File.pathSeparator}${System.getenv("PATH")}",
                        )
                    }
                }
        }
    }
}

tasks.whenTaskAdded {
    when (name) {
        "mergeDebugJniLibFolders", "mergeReleaseJniLibFolders" -> {
            dependsOn("cargoBuild")
            inputs.dir(layout.buildDirectory.dir("rustJniLibs/android"))
        }
    }
}

tasks.register<Exec>("cargoClean") {
    executable("cargo")
    args("clean")
    workingDir("$projectDir/${cargo.module}")
}
tasks.named("clean").configure { dependsOn("cargoClean") }

dependencies {
    api(libs.androidx.core.ktx)
    api(libs.androidx.lifecycle.livedata.core.ktx)
    api(libs.androidx.preference)
    api(libs.androidx.room.runtime)
    api(libs.androidx.work.multiprocess)
    api(libs.androidx.work.runtime.ktx)
    api(libs.kotlinx.coroutines.android)
    api(libs.material)
    api(libs.timber)
    // The engine's Clash-compatible API client lives here (see api/MeowApi.kt).
    // `api` rather than `implementation` because :mobile consumes the DTOs directly.
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)
    coreLibraryDesugaring(libs.desugar)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit.ktx)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
}
