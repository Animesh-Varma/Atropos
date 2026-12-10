import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Robolectric downloads its android-all jar at test runtime, from Maven Central by
// default. That is outside Gradle's repository config, so it still hits repo1's
// HTTP 429 rate limit. Point it at the same Google mirror Gradle uses.
tasks.withType<Test>().configureEach {
    systemProperty(
        "robolectric.dependency.repo.url",
        "https://maven-central.storage-download.googleapis.com/maven2/"
    )
    systemProperty("robolectric.dependency.repo.id", "google-mirror")
}

// Version is derived from the release tag (VERSION_NAME/VERSION_CODE set by CI).
// The tag and the stamp must agree; otherwise the release fails loudly.
val envVersionName: String? = System.getenv("VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }
val envVersionCode: Int? = System.getenv("VERSION_CODE")?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
val gitRefName: String? = System.getenv("GITHUB_REF_NAME")
val gitRefType: String? = System.getenv("GITHUB_REF_TYPE")

if (envVersionName != null) {
    val parts = envVersionName.split(".")
    if (parts.size != 3 || parts.any { it.toIntOrNull() == null }) {
        throw GradleException("VERSION_NAME '$envVersionName' is not <major>.<minor>.<patch>")
    }
    val expectedCode = parts[0].toInt() * 10000 + parts[1].toInt() * 100 + parts[2].toInt()
    if (envVersionCode == null) {
        throw GradleException("VERSION_CODE is required when VERSION_NAME is set (expected $expectedCode)")
    }
    if (envVersionCode != expectedCode) {
        throw GradleException("VERSION_CODE $envVersionCode does not match VERSION_NAME $envVersionName (expected $expectedCode)")
    }
    // GITHUB_REF_TYPE is "tag" only for tag refs; a dispatch branch named
    // "v..." is still a branch and must not be compared to the version.
    if (gitRefType == "tag" && gitRefName != null && gitRefName != "v$envVersionName") {
        throw GradleException("Tag '$gitRefName' disagrees with VERSION_NAME '$envVersionName'")
    }
}

// Signing hook: only when all four signing values are present. Partial secrets
// fail loudly; absent secrets produce an unsigned artifact (never a fake signature).
// Prefixed env* so the lambda below cannot resolve these names back to the
// SigningConfig properties they are being assigned to (that was a self-assignment bug).
val envKeystorePath = System.getenv("KEYSTORE_PATH")?.trim().orEmpty()
val envKeyAlias = System.getenv("KEY_ALIAS")?.trim().orEmpty()
val envStorePassword = System.getenv("STORE_PASSWORD").orEmpty()
val envKeyPassword = System.getenv("KEY_PASSWORD").orEmpty()
val signingValues = listOf(envKeystorePath, envKeyAlias, envStorePassword, envKeyPassword)
val presentSigningValues = signingValues.count { it.isNotEmpty() }
if (presentSigningValues != 0 && presentSigningValues != signingValues.size) {
    throw GradleException(
        "Incomplete release signing configuration: provide KEYSTORE_PATH, KEY_ALIAS, STORE_PASSWORD and KEY_PASSWORD, or none."
    )
}
val canSignRelease = presentSigningValues == signingValues.size

android {
    namespace = "dev.animeshvarma.atropos"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.animeshvarma.atropos"
        minSdk = 26 // Android 8 (Oreo)
        targetSdk = 36 // Android 16 (Baklava)
        // Schema: Positional logic (Major*10000 + Minor*100 + Patch).
        // Example: 10208 = 10000 (v1.x.x Major) + 200 (vx.2.x Minor) + 8 (vx.x.8 Patch).
        //
        // Dev Schema: Tens place >= 5 designates alpha/dev builds.
        // Note: Dev builds use the last production base to ensure incremental ordering.
        // Example: 451 = 400 (prior minor base for v0.4.x) + 50 (dev offset) + 1 (build).
        // Dev schema: production base + 50 + build number, so dev builds sort above the
        // release they precede and below the next one. v1.0.0 development starts at 10051.
        // Example: 10051 = 10000 (v1.0.0 base) + 50 (dev offset) + 1 (build).
        // Release builds override both from the tag; dev builds use these defaults.
        versionCode = envVersionCode ?: 10051
        versionName = envVersionName ?: "1.0.0-dev1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        if (canSignRelease) {
            create("release") {
                storeFile = file(envKeystorePath)
                storePassword = envStorePassword
                keyAlias = envKeyAlias
                keyPassword = envKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Null when no signing secrets are configured -> Gradle emits app-release-unsigned.apk.
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

dependencies {
    // Core
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.activity:activity-compose:1.12.2")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.material3:material3:1.5.0-alpha11")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")

    // CameraX (For Continuous Buffer Recording)
    val cameraxVersion = "1.5.0-alpha01"
    implementation("androidx.camera:camera-core:${cameraxVersion}")
    implementation("androidx.camera:camera-camera2:${cameraxVersion}")
    implementation("androidx.camera:camera-lifecycle:${cameraxVersion}")
    implementation("androidx.camera:camera-video:${cameraxVersion}")
    implementation("androidx.camera:camera-view:${cameraxVersion}")

    // Media3 (For the Video Editor Preview)
    val media3Version = "1.5.0"
    implementation("androidx.media3:media3-exoplayer:${media3Version}")
    implementation("androidx.media3:media3-ui:${media3Version}")
    implementation("androidx.media3:media3-transformer:${media3Version}") // For video cutting

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.10.2")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}