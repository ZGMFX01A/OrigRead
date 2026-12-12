import java.util.Properties
import org.jetbrains.kotlin.compose.compiler.gradle.ComposeFeatureFlag

plugins {
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.room)
    alias(libs.plugins.hilt)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.kotlin.parcelize)
}

fun fetchGitCommitHash(): String {
    val process =
        ProcessBuilder("git", "rev-parse", "--verify", "--short", "HEAD")
            .redirectErrorStream(true)
            .start()
    return process.inputStream.bufferedReader().use { it.readText().trim() }
}

val gitCommitHash = fetchGitCommitHash()
val releaseVersion = System.getenv("RELEASE_VERSION")?.takeIf { it.isNotBlank() }
// 标签构建优先采用发布标签；本地与普通分支构建默认使用当前正式版版本号。
val normalizedVersionName = releaseVersion?.removePrefix("v") ?: "1.0.0"
val releaseKeyProps = Properties()
val debugKeyProps = Properties()
val releaseKeyPropsFile: File = rootProject.file("signature/keystore_release.properties")
val debugKeyPropsFile: File = rootProject.file("signature/keystore.properties")
if (releaseKeyPropsFile.isFile) releaseKeyPropsFile.inputStream().use(releaseKeyProps::load)
if (debugKeyPropsFile.isFile) debugKeyPropsFile.inputStream().use(debugKeyProps::load)

// 在执行任务前检查实际任务图，也覆盖 assemble/bundle 等聚合任务。
gradle.taskGraph.whenReady {
    val packagesRelease = allTasks.any {
        it.project == project && Regex("^(assemble|bundle|package).*Release(UniversalApk|Bundle)?$", RegexOption.IGNORE_CASE).matches(it.name)
    }
    if (packagesRelease) {
        val required = listOf("keyAlias", "keyPassword", "storeFile", "storePassword")
        if (!releaseKeyPropsFile.isFile || required.any { releaseKeyProps.getProperty(it).isNullOrBlank() }) {
            throw GradleException("Release 打包必须完整配置 signature/keystore_release.properties；禁止使用 Debug 签名")
        }
        if (!file(releaseKeyProps.getProperty("storeFile")).isFile) {
            throw GradleException("Release keystore 文件不存在，请检查 signature/keystore_release.properties")
        }
    }
}

android {
    compileSdk = 36

    defaultConfig {
        applicationId = "me.ash.reader"
        minSdk = 26
        targetSdk = 34
        // v1.0.0 正式版递增安装版本号，确保可覆盖升级此前的开发版本。
        versionCode = 50
        versionName = normalizedVersionName

        buildConfigField(
            "String",
            "USER_AGENT_STRING",
            "\"OrigRead/${versionName}(${versionCode})\"",
        )

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        ksp { arg("room.incremental", "true") }
    }

    // Room Gradle Plugin 要求 schemaDirectory 配置在 android 层；这样 KSP/compile task 才会把 schema
    // 作为正式 input/output 跟踪并稳定导出。KSP 可直接写入该目录，后续 copyRoomSchemas 无额外来源时允许 NO-SOURCE。
    room { schemaDirectory("$projectDir/schemas") }

    flavorDimensions.addAll(listOf("edition", "channel"))
    productFlavors {
        create("standard") {
            isDefault = true
            dimension = "edition"
            buildConfigField("String", "EDITION", "\"standard\"")
        }
        create("llm") {
            dimension = "edition"
            applicationIdSuffix = ".llm"
            buildConfigField("String", "EDITION", "\"llm\"")
        }
        create("github") {
            isDefault = true
            dimension = "channel"
            buildConfigField("String", "CHANNEL", "\"github\"")
        }
        create("fdroid") {
            dimension = "channel"
            buildConfigField("String", "CHANNEL", "\"fdroid\"")
        }
        create("googlePlay") {
            dimension = "channel"
            applicationIdSuffix = ".google.play"
            buildConfigField("String", "CHANNEL", "\"googlePlay\"")
        }
    }
    sourceSets.getByName("standard") {
        // Standard 直接复用现有 LLM 功能源码；LLM 代码仍物理保留在 src/llm 下。
        // R02 起同时复用 LLM 版既有 Edition bridge / Prompt / Backup 实现；不复制、不迁移业务代码。
        java.srcDir("src/llm/java/me/ash/reader/llm")
        java.srcDir("src/llm/java/me/ash/reader/ui/page/home/reading")
        java.srcDir("src/llm/java/me/ash/reader/ui/page/nav3")
        java.srcDir("src/llm/java/me/ash/reader/infrastructure/ai")
        java.srcDir("src/llm/java/me/ash/reader/infrastructure/backup")
        res.srcDir("src/llm/common-res")
    }
    sourceSets.getByName("llm") {
        // LLM 功能文案继续放在 src/llm，仅把品牌资源与可复用功能资源分开。
        res.srcDir("src/llm/common-res")
    }
    signingConfigs {
        getByName("debug") {
            if (debugKeyPropsFile.isFile) {
                keyAlias = debugKeyProps.getProperty("keyAlias")
                keyPassword = debugKeyProps.getProperty("keyPassword")
                storeFile = debugKeyProps.getProperty("storeFile")?.let { file(it) }
                storePassword = debugKeyProps.getProperty("storePassword")
            }
        }
        create("release") {
            keyAlias = releaseKeyProps["keyAlias"] as String?
            keyPassword = releaseKeyProps["keyPassword"] as String?
            storeFile = releaseKeyProps["storeFile"]?.let { file(it as String) }
            storePassword = releaseKeyProps["storePassword"] as String?
        }
    }
    lint { disable.addAll(listOf("MissingTranslation", "ExtraTranslation")) }
    buildTypes {
        getByName("release") {
            // 发布包只包含 ARM64 原生库，避免重复打入 ML Kit。
            ndk { abiFilters += "arm64-v8a" }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
        getByName("debug") {
            // 调试包同时供 ARM64 真机与本机 x86_64 模拟器联调。
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    applicationVariants.all {
        val edition = productFlavors.firstOrNull { it.dimension == "edition" }?.name ?: "standard"
        val artifactName = if (edition == "llm") "OrigRead-X" else "OrigRead"
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                if (releaseVersion != null) {
                    "${artifactName}-${releaseVersion}.apk"
                } else {
                    "${artifactName}-${defaultConfig.versionName}-${gitCommitHash}.apk"
                }
        }
    }
    kotlinOptions {
        freeCompilerArgs = freeCompilerArgs + "-opt-in=kotlin.RequiresOptIn"
        jvmTarget = JavaVersion.VERSION_11.toString()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures { buildConfig = true }
    packaging {
        resources.excludes.add("/META-INF/{AL2.0,LGPL2.1}")
        resources.excludes.add("rome-utils-*.jar")
    }
    androidResources { generateLocaleConfig = true }
    composeCompiler { featureFlags = setOf(ComposeFeatureFlag.PausableComposition) }
    namespace = "me.ash.reader"
}

aboutLibraries {
    // 构建时不访问 GitHub API，避免匿名请求限额导致本地编译阻塞。
    offlineMode = true
    excludeFields = arrayOf("generated")
}

dependencies {
    // 应用内 APK 自更新仅属于 GitHub 渠道；F-Droid / Google Play 不打入下载库及其 Manifest 组件。
    "githubImplementation"(libs.app.updater)

    // AboutLibraries
    implementation(libs.aboutlibraries.core)
    implementation(libs.aboutlibraries.compose)

    // Compose
    implementation(libs.compose.html)
    implementation(platform(libs.compose.bom.alpha))
    implementation(libs.androidx.ui.graphics)
    androidTestImplementation(platform(libs.compose.bom.stable))
    implementation(libs.compose.animation.graphics)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.util)
    implementation(libs.compose.material)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui.tooling)
    implementation(libs.compose.ui.tooling.preview)
    androidTestImplementation(libs.compose.ui.test.junit4)
    implementation(libs.compose.material3)

    // LLM edition 富文本公式渲染。Standard 不引入，避免普通阅读版承担额外公式字体/解析依赖。
    "llmImplementation"(libs.latex.base)
    "llmImplementation"(libs.latex.parser)
    "llmImplementation"(libs.latex.renderer)
    "llmImplementation"(libs.codehigh.parser)
    "llmImplementation"(libs.codehigh.render)
    "llmImplementation"(libs.diagram.render)
    "standardImplementation"(libs.latex.base)
    "standardImplementation"(libs.latex.parser)
    "standardImplementation"(libs.latex.renderer)
    "standardImplementation"(libs.codehigh.parser)
    "standardImplementation"(libs.codehigh.render)
    "standardImplementation"(libs.diagram.render)

    // Coil
    implementation(libs.coil.base)
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)
    implementation(libs.coil.gif)

    // Hilt
    implementation(libs.hilt.work)
    implementation(libs.hilt.android)
    androidTestImplementation(platform(libs.compose.bom.stable))
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    ksp(libs.hilt.android.compiler)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.viewmodel)

    // AndroidX
    implementation(libs.android.svg)
    implementation(libs.opml.parser)
    implementation(libs.readability4j)
    implementation(libs.rome)
    implementation(libs.rome.modules)
    implementation(libs.telephoto)
    implementation(libs.okhttp)
    implementation(libs.okhttp.coroutines)
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.profileinstaller)
    implementation(libs.work.runtime.ktx)
    implementation(libs.datastore.preferences)
    implementation(libs.room.paging)
    implementation(libs.room.common)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.paging.common.ktx)
    implementation(libs.paging.runtime.ktx)
    implementation(libs.paging.compose)
    implementation(libs.browser)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.process)
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.appcompat)
    implementation(libs.glance.appwidget)
    implementation(libs.glance.appwidget.preview)
    implementation(libs.glance.material3)
    implementation(libs.glance.preview)
    implementation(libs.mlkit.translate)
    implementation(libs.mlkit.language.id)

    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    //    implementation(libs.compose.material3.adaptive.navigation3)
    implementation(libs.lifecycle.viewmodel.navigation3)
    implementation(libs.navigationevent)
    implementation(libs.compose.material3.adaptive.navigation)
    implementation(libs.compose.material3.adaptive.layout)

    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.timber)

    // Testing
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit.ext)
    androidTestImplementation(libs.espresso)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.room.testing)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.junit.jupiter)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.json.jvm)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

/**
 * GitHub 渠道的两个 Edition 作为同一版本发布。
 *
 * 现有 GitHub Actions 已同时调用 Standard/X 两个 Release task；这里补上 Gradle 侧硬门禁，
 * 避免 Tag Workflow 跳过测试或某一 Edition 构建/版本异常时仍继续上传 Release。
 */
val verifyGithubReleasePair =
    tasks.register("verifyGithubReleasePair") {
        group = "verification"
        description = "Verify OrigRead and OrigRead X GitHub release APKs are a complete same-version pair."

        doLast {
            data class ReleaseMetadata(
                val applicationId: String,
                val versionCode: Int,
                val versionName: String,
                val outputFile: String,
            )

            fun readMetadata(relativePath: String): ReleaseMetadata {
                val metadataFile = file(relativePath)
                check(metadataFile.isFile) { "Release metadata missing: ${metadataFile.path}" }
                val content = metadataFile.readText()

                fun stringField(name: String): String =
                    Regex("\\\"$name\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"")
                        .find(content)
                        ?.groupValues
                        ?.get(1)
                        ?: error("Release metadata missing field: $name")

                fun intField(name: String): Int =
                    Regex("\\\"$name\\\"\\s*:\\s*(\\d+)")
                        .find(content)
                        ?.groupValues
                        ?.get(1)
                        ?.toInt()
                        ?: error("Release metadata missing field: $name")

                return ReleaseMetadata(
                    applicationId = stringField("applicationId"),
                    versionCode = intField("versionCode"),
                    versionName = stringField("versionName"),
                    outputFile = stringField("outputFile"),
                )
            }

            val standardDir = file("build/outputs/apk/standardGithub/release")
            val llmDir = file("build/outputs/apk/llmGithub/release")
            val standard = readMetadata("build/outputs/apk/standardGithub/release/output-metadata.json")
            val llm = readMetadata("build/outputs/apk/llmGithub/release/output-metadata.json")

            check(standard.applicationId == "me.ash.reader") {
                "Unexpected Standard applicationId: ${standard.applicationId}"
            }
            check(llm.applicationId == "me.ash.reader.llm") {
                "Unexpected OrigRead X applicationId: ${llm.applicationId}"
            }
            check(standard.versionCode == llm.versionCode) {
                "Edition versionCode mismatch: Standard=${standard.versionCode}, X=${llm.versionCode}"
            }
            check(standard.versionName == llm.versionName) {
                "Edition versionName mismatch: Standard=${standard.versionName}, X=${llm.versionName}"
            }
            check(standard.versionName == normalizedVersionName) {
                "Release versionName mismatch: expected=$normalizedVersionName actual=${standard.versionName}"
            }

            val versionSuffix = releaseVersion ?: "${normalizedVersionName}-${gitCommitHash}"
            val expectedStandardFile = "OrigRead-${versionSuffix}.apk"
            val expectedLlmFile = "OrigRead-X-${versionSuffix}.apk"
            check(standard.outputFile == expectedStandardFile) {
                "Unexpected Standard release filename: ${standard.outputFile}"
            }
            check(llm.outputFile == expectedLlmFile) {
                "Unexpected OrigRead X release filename: ${llm.outputFile}"
            }
            check(standardDir.resolve(standard.outputFile).isFile) {
                "Standard release APK missing: ${standard.outputFile}"
            }
            check(llmDir.resolve(llm.outputFile).isFile) {
                "OrigRead X release APK missing: ${llm.outputFile}"
            }

            println(
                "Verified OrigRead release pair: " +
                    "versionName=${standard.versionName}, versionCode=${standard.versionCode}, " +
                    "Standard=${standard.outputFile}, X=${llm.outputFile}"
            )
        }
    }

// GitHub Release 的现有 Workflow 以 X Release task 作为双包构建链的最后一个任务。
// 因此在这里强制补齐另一 Edition 和双 Edition Release 单测，并在完成后执行成对校验。
tasks.matching { it.name == "assembleLlmGithubRelease" }.configureEach {
    dependsOn(
        "assembleStandardGithubRelease",
        "testStandardGithubReleaseUnitTest",
        "testLlmGithubReleaseUnitTest",
    )
    finalizedBy(verifyGithubReleasePair)
}
