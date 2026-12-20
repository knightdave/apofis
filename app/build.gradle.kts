import com.android.build.api.variant.HostTestBuilder
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "xyz.rycerz.apofis"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        applicationId = "xyz.rycerz.apofis"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = System.getenv("APOFIS_VERSION_CODE")?.toInt() ?: 1
        versionName = System.getenv("APOFIS_VERSION_NAME") ?: "dev"
        buildConfigField("String", "SERVER_COMMIT", "\"\"")
    }

    // Release signing needs all four variables; with none set the release APK is unsigned.
    val signingVars = listOf("APOFIS_KEYSTORE_FILE", "APOFIS_KEYSTORE_PASSWORD", "APOFIS_KEY_ALIAS", "APOFIS_KEY_PASSWORD")
    val signingEnv = signingVars.associateWith { System.getenv(it)?.takeIf(String::isNotEmpty) }
    val missingSigning = signingEnv.filterValues { it == null }.keys
    if (missingSigning.isNotEmpty() && missingSigning.size < signingVars.size) {
        throw GradleException("Release signing is partly configured. Missing or empty: ${missingSigning.joinToString()}")
    }
    val signRelease = missingSigning.isEmpty()
    signingConfigs {
        if (signRelease) {
            create("release") {
                storeFile = file(signingEnv.getValue("APOFIS_KEYSTORE_FILE")!!)
                storePassword = signingEnv["APOFIS_KEYSTORE_PASSWORD"]
                keyAlias = signingEnv["APOFIS_KEY_ALIAS"]
                keyPassword = signingEnv["APOFIS_KEY_PASSWORD"]
            }
        }
    }

    buildTypes {
        release {
            buildConfigField("String", "SERVER_COMMIT", "\"${System.getenv("APOFIS_COMMIT")?.takeIf { it.matches(Regex("^[0-9a-f]{40}$")) }.orEmpty()}\"")
            isMinifyEnabled = false
            if (signRelease) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true // BuildConfig.DEBUG keeps test probes out of release
    }

    // Third-party license texts ship verbatim from the repository's licenses/ directory.
    sourceSets.getByName("main").assets.directories.add(rootProject.file("licenses").path)

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // runTest's own limit (60 s by default) must fire after the tests' inner 60 s watchdogs, so a hang names its line.
        unitTests.all {
            it.systemProperty("kotlinx.coroutines.test.default_timeout", "180s")
            // Test JVMs are reused across classes; several of them run at once to use the machine's cores.
            it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 4).coerceAtLeast(1)
            // A JVM now runs many classes in turn, so it gets more than the default 512 MB heap.
            it.maxHeapSize = "2g"
            // The runner must show a failed assertion's message and its full exception.
            it.testLogging {
                events("failed")
                exceptionFormat = TestExceptionFormat.FULL
            }
        }
    }
}

// Partition Gradle's normal test discovery, not a list of source files or test-name patterns.
// Keep nested classes with their owner. Without the CI property the suite is unchanged.
providers.gradleProperty("debugTestShard").orNull?.let { shard ->
    val (index, count) = shard.split('/').also { require(it.size == 2) }.map(String::toInt)
    require(index in 0 until count) { "Expected debugTestShard=index/count (zero-based), got $shard" }
    tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }.configureEach {
        inputs.property("debugTestShard", shard)
        exclude { entry ->
            val owner = entry.path.substringBefore('$').removeSuffix(".class")
            !entry.isDirectory && Math.floorMod(owner.hashCode(), count) != index
        }
    }
}

// AGP 9 builds unit tests for debug only. Release runs exactly ReleasePolicyTest (CI and the task commands filter to it):
// the rest of the suite needs the debug-only Compose test host.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true }
}

// The connector's Web Push key manager is never used (PushReceiver and every call pass PlainKeyManager): no tink.
configurations.all { exclude(group = "com.google.crypto.tink") }

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.work.runtime)
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.commonmark.ext.task.list.items)
    implementation(libs.unifiedpush.connector)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.androidx.test.espresso.core)
    // Gestures, focus and the frame clock in Compose tests; test only, never on the release classpath.
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
