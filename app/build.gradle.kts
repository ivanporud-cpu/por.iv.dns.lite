plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val envGithubRepo = (System.getenv("GITHUB_REPOSITORY")?.takeIf { it.isNotBlank() } ?: "ivanporud-cpu/por.iv.dns.lite").trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

val envNdkVersion = (System.getenv("ANDROID_NDK_VERSION") ?: "").trim()

val signingStorePath = (System.getenv("SIGNING_KEYSTORE_PATH") ?: "").trim()
val signingStorePass = System.getenv("SIGNING_STORE_PASSWORD").takeIf { !it.isNullOrBlank() } ?: "tvlite2026"
val signingKeyAlias = System.getenv("SIGNING_KEY_ALIAS").takeIf { !it.isNullOrBlank() } ?: "tvlite"
val signingKeyPass = System.getenv("SIGNING_KEY_PASSWORD").takeIf { !it.isNullOrBlank() } ?: "tvlite2026"

val baseCode = 215
val baseMajor = 2
val baseMinor = 0
val basePatch = 10

val isCiBuild = (System.getenv("CI") ?: "").equals("true", ignoreCase = true) ||
    !System.getenv("GITHUB_RUN_NUMBER").isNullOrBlank()

val buildOffset: Int = if (isCiBuild) {
    (System.getenv("GITHUB_RUN_NUMBER") ?: "1").trim().toIntOrNull()?.coerceAtLeast(1) ?: 1
} else {
    1
}

val computedCode = baseCode + buildOffset
val computedName = "$baseMajor.$baseMinor.${basePatch + buildOffset}"
println(">>> ByeDPI TV Lite Auto-Version: v$computedName (code=$computedCode, CI=$isCiBuild)")

val abis = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

android {
    namespace = "ru.muratoptimizer.byedpitvlite"
    compileSdk = 35
    if (envNdkVersion.isNotEmpty()) {
        ndkVersion = envNdkVersion
    }

    defaultConfig {
        applicationId = "ru.muratoptimizer.byedpitvlite"
        minSdk = 24
        targetSdk = 34
        versionCode = computedCode
        versionName = if (isCiBuild) computedName else "2.0.11"

        buildConfigField("String", "DEFAULT_GITHUB_REPO", "\"$envGithubRepo\"")

        ndk {
            abiFilters.addAll(abis)
        }
    }

    buildFeatures {
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("stable") {
            storeFile = if (signingStorePath.isNotEmpty()) file(signingStorePath) else file("tvlite_signing.keystore")
            storePassword = signingStorePass
            keyAlias = signingKeyAlias
            keyPassword = signingKeyPass
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("stable")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

tasks.register("exportVersionInfo") {
    group = "versioning"
    doLast {
        val outFile = layout.buildDirectory.file("version_info.env").get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText("VERSION_NAME=$computedName\nVERSION_CODE=$computedCode\n")
        println("Exported version info to ${outFile.absolutePath}")
    }
}

fun resolveNdkBuildExecutable(): File {
    val isWin = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val binName = if (isWin) "ndk-build.cmd" else "ndk-build"
    val candidates = mutableListOf<File>()
    for (envKey in listOf("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK_LATEST_HOME")) {
        val dir = System.getenv(envKey)?.trim().orEmpty()
        if (dir.isNotEmpty()) candidates.add(File(dir, binName))
    }
    try { candidates.add(File(android.ndkDirectory, binName)) } catch (_: Exception) {}
    for (sdkKey in listOf("ANDROID_SDK_ROOT", "ANDROID_HOME")) {
        val sdk = System.getenv(sdkKey)?.trim().orEmpty()
        if (sdk.isNotEmpty()) {
            File(sdk, "ndk").listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }
                ?.forEach { candidates.add(File(it, binName)) }
        }
    }
    return candidates.firstOrNull { it.isFile }
        ?: throw GradleException("ndk-build not found!")
}

tasks.register("runNdkBuild") {
    group = "build"
    doLast {
        val required = abis.map { file("src/main/jniLibs/$it/libhev-socks5-tunnel.so") }
        if (required.all { it.isFile }) {
            println("libhev-socks5-tunnel.so already built for all ABIs")
            return@doLast
        }
        val ndkBuild = resolveNdkBuildExecutable()
        exec {
            workingDir = projectDir
            executable = ndkBuild.absolutePath
            args(
                "-j4",
                "NDK_PROJECT_PATH=build/intermediates/ndkBuild",
                "NDK_LIBS_OUT=src/main/jniLibs",
                "APP_BUILD_SCRIPT=src/main/jni/Android.mk",
                "NDK_APPLICATION_MK=src/main/jni/Application.mk"
            )
        }
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn("runNdkBuild", "exportVersionInfo")
}
