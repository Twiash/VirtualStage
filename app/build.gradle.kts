import java.io.StringReader
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val keystoreText = providers
    .fileContents(rootProject.layout.projectDirectory.file("keystore.properties"))
    .asText
    .orNull
val keystoreProperties = Properties()
keystoreText?.let { keystoreProperties.load(StringReader(it)) }
val releaseStoreFile = rootProject.file(
    keystoreProperties.getProperty("storeFile") ?: "virtualstage-release.jks"
)
val hasReleaseKeystore = keystoreText != null && releaseStoreFile.exists()

fun latestGitTag(fallback: String): String {
    val described = try {
        providers.exec {
            commandLine("git", "describe", "--tags", "--abbrev=0")
            isIgnoreExitValue = true
        }.standardOutput.asText.getOrElse("").trim()
    } catch (_: Throwable) {
        ""
    }
    return described.ifEmpty { fallback }
}

fun versionNameFromTag(tag: String): String {
    val prefix = tag.substringBefore('-', "")
    return if (prefix.isNotEmpty() && prefix.all { it.isDigit() }) {
        tag.substringAfter('-')
    } else {
        tag.removePrefix("v")
    }
}

fun upstreamCommitCount(): Int {
    val counts = listOf("origin/master", "origin/main", "HEAD").mapNotNull { ref ->
        try {
            providers.exec {
                commandLine("git", "rev-list", "--count", ref)
                isIgnoreExitValue = true
            }.standardOutput.asText.getOrElse("").trim().toIntOrNull()?.takeIf { it > 0 }
        } catch (_: Throwable) {
            null
        }
    }
    return counts.maxOrNull() ?: 1
}

fun isWorkTreeDirty(): Boolean = try {
    providers.exec {
        commandLine("git", "status", "--porcelain")
        isIgnoreExitValue = true
    }.standardOutput.asText.getOrElse("").trim().isNotEmpty()
} catch (_: Throwable) {
    false
}

val versionCodeOffset = 100
val fallbackVersionName = "0.1.0-beta"
val isShizukuOnly = (findProperty("shizukuOnly") as String?)?.equals("true", ignoreCase = true) == true
val customAppId = (findProperty("virtualStageAppId") as String?)?.takeIf { it.isNotBlank() }
val customAppLabel = (findProperty("virtualStageAppLabel") as String?)?.takeIf { it.isNotBlank() }
val releaseVersionName = versionNameFromTag(latestGitTag(fallbackVersionName))
val appVersionName = (findProperty("virtualStageVersionName") as String?)?.takeIf { it.isNotBlank() }
    ?: if (isWorkTreeDirty()) "$releaseVersionName-local" else releaseVersionName
val appVersionCode = (findProperty("virtualStageVersionCode") as String?)?.toIntOrNull()
    ?: (versionCodeOffset + upstreamCommitCount())

fun getGitBuildId(): String {
    val sha = try {
        providers.exec {
            commandLine("git", "rev-parse", "--short", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.getOrElse("").trim()
    } catch (_: Throwable) {
        ""
    }
    val dirty = try {
        providers.exec {
            commandLine("git", "status", "--porcelain")
            isIgnoreExitValue = true
        }.standardOutput.asText.getOrElse("").trim().isNotEmpty()
    } catch (_: Throwable) {
        false
    }
    return sha.ifEmpty { "dev" } + if (dirty) "-dirty" else ""
}

fun computeHookContentHash(): String {
    val hookDir = file("src/main/java/com/virtualstage/hook")
    val relPaths = buildList {
        if (hookDir.exists()) {
            hookDir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { add("src/main/java/com/virtualstage/hook/" + it.relativeTo(hookDir).invariantSeparatorsPath) }
        }
        add("src/main/java/com/virtualstage/model/HookContractModels.kt")
    }.sorted()

    val md = MessageDigest.getInstance("SHA-256")
    for (rel in relPaths) {
        val text = providers.fileContents(layout.projectDirectory.file(rel)).asText.orNull ?: continue
        md.update(rel.toByteArray(Charsets.UTF_8))
        md.update(text.toByteArray(Charsets.UTF_8))
    }
    return md.digest().joinToString("") { "%02x".format(it) }.take(12)
}

android {
    namespace = "com.virtualstage"
    compileSdk = 37

    defaultConfig {
        applicationId = customAppId ?: if (isShizukuOnly) "com.twiash.displaystage" else "io.github.linoleic.virtualstage"
        minSdk = 30
        targetSdk = 36
        versionCode = appVersionCode
        versionName = if (isShizukuOnly && !appVersionName.endsWith("-shizuku")) "$appVersionName-shizuku" else appVersionName
        manifestPlaceholders["appLabel"] = customAppLabel ?: if (isShizukuOnly) "DisplayStage" else "@string/app_name"
        buildConfigField("boolean", "SHIZUKU_ONLY", isShizukuOnly.toString())
        buildConfigField("String", "HOOK_BUILD_ID", "\"${getGitBuildId()}\"")
        buildConfigField("String", "HOOK_CONTENT_HASH", "\"${computeHookContentHash()}\"")
    }

    if (isShizukuOnly) {
        sourceSets.getByName("debug").manifest.srcFile("src/shizukuOnly/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/shizukuOnly/AndroidManifest.xml")
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = releaseStoreFile
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                if (isShizukuOnly) "proguard-shizuku-only.pro" else "proguard-rules.pro"
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                signingConfig = signingConfigs.getByName("debug")
                logger.warn("Warning: Release keystore not found or not configured! Falling back to debug signing config.")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
        shaders = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            if (isShizukuOnly) {
                excludes += "/META-INF/xposed/**"
            }
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended")
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation(libs.kotlinx.coroutines.test)

    compileOnly(libs.libxposed.api)
}
