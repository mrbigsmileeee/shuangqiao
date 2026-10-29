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
        versionCode = 4
        versionName = "0.9.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
}
