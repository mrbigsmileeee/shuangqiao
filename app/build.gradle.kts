import java.util.Properties

plugins {
    id("com.android.application")
}

// ---------------------------------------------------------------------------
// Release signing (local-only, never committed).
//
// The keystore + passwords live OUTSIDE this repo: the paths/passwords sit in the gitignored
// local.properties, the keystore file itself on an offline I-drive backup. CI / forks /
// contributors have none of it, and that MUST NOT break their debug builds or unit tests.
//
// But a *release artifact* must never be produced with the debug key, so release-artifact
// tasks FAIL CLOSED via the taskGraph guard at the bottom of this file.
//
// Scope rule (important): this check must NOT live in the configuration phase. An
// unconditional error() while configuring buildTypes.release also poisons assembleDebug and
// test for everyone without the keystore. The guard below therefore runs at
// task-graph-ready time, i.e. only when release artifacts were actually requested.
// ---------------------------------------------------------------------------
val requiredReleaseKeys = listOf(
    "RELEASE_STORE_FILE",
    "RELEASE_STORE_PASSWORD",
    "RELEASE_KEY_ALIAS",
    "RELEASE_KEY_PASSWORD",
)

// Use the standard .properties parser so escaped Windows drive separators such as
// `I\:/keys/release.keystore` are decoded correctly and Android Lint accepts the file.
val releaseProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.reader(Charsets.UTF_8).use(::load)
    }
}

// Blank / whitespace-only values count as MISSING (a bare "RELEASE_KEY_ALIAS=" is not configured).
val releasePropsTrimmed: Map<String, String?> =
    requiredReleaseKeys.associateWith { releaseProps.getProperty(it)?.trim()?.takeIf(String::isNotEmpty) }
val missingReleaseKeys: List<String> = releasePropsTrimmed.filter { it.value == null }.keys.toList()
val releaseSigningReady: Boolean = missingReleaseKeys.isEmpty()

android {
    namespace = "com.shuangqiao.ancsdetector"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.shuangqiao.ancsdetector"
        minSdk = 26
        targetSdk = 36
        versionCode = 8
        versionName = "0.9.4"

        // B 实验候选开关：默认全变体开启（作为默认恢复路径修复长断连不恢复缺陷）；
        // 如需回到仅实验形态，改回 false 即可。expb 变体仍显式 true。
        buildConfigField("boolean", "ENABLE_CANDIDATE_RECOVERY", "true")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Launcher label is injected per-buildType via ${appLabel}; default = normal app name.
        manifestPlaceholders["appLabel"] = "@string/app_name"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // AGP 9.x 默认关闭 BuildConfig 生成；expb 变体需要用 BuildConfig 开关启用 B 候选。
    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        // Only register the release config when all four params are present AND non-blank.
        if (releaseSigningReady) {
            val cfg = releasePropsTrimmed.mapValues { (_, v) -> v!! }
            create("release") {
                storeFile = rootProject.file(cfg.getValue("RELEASE_STORE_FILE"))
                storePassword = cfg.getValue("RELEASE_STORE_PASSWORD")
                keyAlias = cfg.getValue("RELEASE_KEY_ALIAS")
                keyPassword = cfg.getValue("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        create("demo") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".demo"
            versionNameSuffix = "-demo"
            matchingFallbacks += listOf("debug")
            // Distinct home-screen name so the test build is not confused with the release.
            manifestPlaceholders["appLabel"] = "双机验证码 Demo"
        }
        // 受控实验包：与 demo 同 applicationId(.demo)、同调试签名，版本号 +1 以支持覆盖升级；
        // 唯一行为差异是显式开启 B 候选(CandidateDirectReconnectPolicy)。生产默认 demo/release 仍 false。
        create("expb") {
            initWith(getByName("demo"))
            matchingFallbacks += listOf("debug")
            versionNameSuffix = "-expB"
            buildConfigField("boolean", "ENABLE_CANDIDATE_RECOVERY", "true")
            manifestPlaceholders["appLabel"] = "双机验证码 ExpB"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // Bind the release key when configured. When it is NOT configured we deliberately
            // leave signingConfig unset instead of falling back to the debug key: the taskGraph
            // guard below aborts any release-artifact task before an APK/AAB can be produced.
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // 受控实验包 expb 的版本号覆盖改由文件末尾的 androidComponents.onVariants 处理。

    // AncsAttributeFetcher logs via android.util.Log.w (Flyme only surfaces W+). JVM unit tests
    // have no android runtime, so let the framework stubs return defaults instead of throwing.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// ---------------------------------------------------------------------------
// FAIL CLOSED guard — release artifacts only.
//
// Runs at task-graph-ready time (NOT configuration time), so `assembleDebug`, `test` and
// `testDebugUnitTest` stay green for anyone without the release keystore, while any task that
// would actually emit a signed release artifact aborts with an actionable error.
// ---------------------------------------------------------------------------
gradle.taskGraph.whenReady {
    val producesReleaseArtifact = allTasks.any { task ->
        task.name == "validateSigningRelease" ||
            (
                task.name.contains("Release") &&
                    (
                        task.name.startsWith("assemble") ||
                            task.name.startsWith("bundle") ||
                            task.name.startsWith("install") ||
                            task.name.startsWith("sign")
                        )
                )
    }
    if (producesReleaseArtifact && !releaseSigningReady) {
        throw org.gradle.api.GradleException(
            "Release signing NOT configured — aborting. Missing/blank: " +
                "${missingReleaseKeys.joinToString(", ")}. " +
                "Set RELEASE_STORE_FILE / RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS / " +
                "RELEASE_KEY_PASSWORD in the gitignored local.properties (all four must be non-empty). " +
                "Release artifacts must never fall back to the debug key."
        )
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    // 用于调度器单元测试的 runTest / TestDispatcher（版本与 coroutines-android 对齐）。
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")

    // -----------------------------------------------------------------------
    // 隔离 instrumentation 的**最小**依赖（Codex 批准：隔离模拟器 + 最小依赖，
    // 继续不引入 Robolectric）。只加这两项，其余一律不加。
    // testInstrumentationRunner 已在 defaultConfig 里指定为 AndroidJUnitRunner。
    // 说明：本条依赖是为后续在隔离 AVD（emulator-*）上验证「真实 SharedPreferences
    // 落盘 / Service 生命周期 / 四语取串」准备的；本轮只做环境准备与依赖解析验证，
    // 尚未编写、也尚未运行任何 instrumentation 测试，不得据此声称那三类证据已取得。
    // -----------------------------------------------------------------------
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
