import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

abstract class GitBuildHashValueSource : ValueSource<String, GitBuildHashValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val rootDir: DirectoryProperty
    }

    override fun obtain(): String {
        val dir = parameters.rootDir.get().asFile
        return try {
            val commit = runGit(dir, "rev-parse", "--short=7", "HEAD").trim()
            if (commit.isEmpty()) return fallbackHash()

            val statusLines = runGit(dir, "status", "--porcelain")
                .lineSequence()
                .map { it.trimEnd() }
                .filter { line ->
                    if (line.length < 4) return@filter false
                    val path = line.substring(3).trim()
                    !path.startsWith(".idea/") &&
                        !path.startsWith(".kotlin/") &&
                        !path.startsWith(".gradle/")
                }
                .toList()

            if (statusLines.isEmpty()) {
                commit
            } else {
                val md = MessageDigest.getInstance("SHA-256")
                md.update(commit.toByteArray(Charsets.UTF_8))
                for (line in statusLines) {
                    md.update(line.toByteArray(Charsets.UTF_8))
                    md.update(0)
                    if (line.startsWith("?? ")) {
                        val rel = line.substring(3).trim().removeSurrounding("\"")
                        val file = File(dir, rel)
                        if (file.isFile && file.length() <= 1_048_576L) {
                            md.update(file.readBytes())
                        }
                    }
                }
                md.update(runGitBytes(dir, "diff", "HEAD"))
                val diffHex = md.digest().take(3).joinToString("") { "%02x".format(it) }
                "$commit-d$diffHex"
            }
        } catch (_: Throwable) {
            fallbackHash()
        }
    }

    private fun runGit(dir: File, vararg args: String): String =
        String(runGitBytes(dir, *args), Charsets.UTF_8)

    private fun runGitBytes(dir: File, vararg args: String): ByteArray {
        val proc = ProcessBuilder(listOf("git") + args.toList())
            .directory(dir)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val out = proc.inputStream.readBytes()
        proc.waitFor()
        return if (proc.exitValue() == 0) out else ByteArray(0)
    }

    private fun fallbackHash(): String =
        (System.currentTimeMillis() / 1_000L).toString(16).takeLast(7)
}

val buildHash: String = providers.of(GitBuildHashValueSource::class) {
    parameters.rootDir.set(rootProject.layout.projectDirectory)
}.get()

android {
    val properties = Properties()
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        localPropertiesFile.inputStream().use { properties.load(it) }
    }

    val signingKeys = listOf("keyStoreFile", "keyStorePassword", "keyAlias", "keyAliasPassword")
    val hasReleaseSigning = signingKeys.all { !properties.getProperty(it).isNullOrBlank() }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(properties.getProperty("keyStoreFile"))
                storePassword = properties.getProperty("keyStorePassword")
                keyAlias = properties.getProperty("keyAlias")
                keyPassword = properties.getProperty("keyAliasPassword")
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    namespace = "com.hchen.superlyricx"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.hchen.superlyricx"
        minSdk = 30
        targetSdk = 37
        versionCode = 2027010202
        versionName = "1.0.0-api102-r4"
        buildConfigField("String", "BUILD_HASH", "\"$buildHash\"")

        ndk {
            @Suppress("ChromeOsAbiSupport")
            abiFilters.add("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
        }

        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        generateLocaleConfig = true
        localeFilters.addAll(listOf("zh-rCN", "zh-rHK", "zh-rTW"))
        ignoreAssetsPatterns.addAll(listOf("PublicSuffixDatabase.list", "baseline.prof", "baseline.profm"))
    }

    packaging {
        // Compress the remaining DEX files for direct APK distribution.
        dex.useLegacyPackaging = true
        resources {
            excludes += listOf(
                "/DebugProbesKt.bin",
                "/kotlin/**",
                "assets/dexopt/baseline.prof",
                "assets/dexopt/baseline.profm",
                "META-INF/version-control-info.textproto",
            )
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = true
        disable += listOf(
            "HighAppVersionCode",
            "IconLocation",
            "AndroidGradlePluginVersion",
            "GradleDependency",
            "NewerVersionAvailable",
            "OldTargetApi",
        )
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    onVariants(selector()) { variant ->
        val buildType = variant.buildType
        variant.outputs.forEach { output ->
            val vName = output.versionName.get()
            val vCode = output.versionCode.get()
            (output as? com.android.build.api.variant.impl.VariantOutputImpl)?.outputFileName?.set(
                "SuperLyricX-v${vName}-${vCode}-${buildHash}-${buildType}.apk"
            )
        }
    }
}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.annotation)

    implementation(platform(libs.compose.bom))
    implementation(libs.foundation.android)
    implementation(libs.activity.compose)
    implementation(libs.ui.graphics)
    implementation(libs.lifecycle.viewmodel.ktx)

    implementation(libs.miuix.core.android)
    implementation(libs.miuix.ui.android)
    implementation(libs.miuix.preference.android)
    implementation(libs.miuix.blur.android)
    implementation(libs.miuix.glass.android)
    implementation(libs.miuix.nav.android)
    implementation(libs.miuix.icons.symbol.android)
    implementation(libs.miuix.material.android)
    implementation(libs.miuix.squircle.android)

    compileOnly(libs.api)
    implementation(libs.service)
    implementation(libs.hooktool.kt)
    implementation(libs.hooktool.xposed)
    implementation(libs.hooktool.utils)
    implementation(libs.superlyricapi)
    implementation(libs.xxpermissions)
    implementation(libs.mmkv)
    implementation(libs.okhttp)

    implementation(project(":core-kernel"))
    implementation(project(":core-fingerprint"))
    implementation(project(":core-network"))
    implementation(project(":core-audio"))
    implementation(project(":core-plugin"))
    implementation(project(":core-service"))

    testImplementation(libs.api)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
