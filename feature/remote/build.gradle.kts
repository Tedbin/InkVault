plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.roborazzi)
}
android {
    namespace = "com.inkvault.feature.remote"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    defaultConfig { minSdk = libs.versions.minSdk.get().toInt() }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlin { jvmToolchain(21) }
    // Robolectric stands up android.jar resources so stringResource resolves on the JVM.
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}
roborazzi {
    outputDir.set(file("src/test/snapshots"))
}
dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:ui"))
    implementation(project(":core:data"))
    // Grid covers decode through the shared thumbnail pipeline at its width buckets.
    implementation(project(":core:thumbnails"))
    // Folder rows show book files only, filtered against the scanner's container set.
    implementation(project(":core:scan"))
    // Last-folder-per-server memory for the browser; stored, never networked.
    implementation(libs.datastore.preferences)
    // DecodeDispatchers.extract: the real RemoteBookOpener binding below runs SMBJ/Commons Net
    // (both blocking by design) off Main on it, same pool local archive extraction already uses.
    implementation(project(":core:decode"))
    // ComicSource: RemoteModule's binding closes RemoteOpenResult.Ready.source on a cancel that
    // lands after the transport is already open. :remote:core depends on this too, but only as
    // `implementation`, so it isn't visible here without its own line.
    implementation(project(":source:api"))
    implementation(project(":source:folder"))
    implementation(project(":remote:core"))
    implementation(project(":remote:sync"))
    implementation(project(":remote:ftp"))
    implementation(project(":remote:smb"))
    // Direct use: the SMB connection tester maps smbj's own exception types.
    // Same Apache-2.0 artifact and version the :remote:smb module uses.
    implementation(libs.smbj)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    // Direct: Robolectric tests take the application context explicitly.
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    // Real in-process FTP server for the probe's behavioural mapping (same trio the
    // :remote:ftp module's own wire tests use). Test-only, off the release classpath.
    testImplementation(libs.ftpserver.core)
    testImplementation(libs.slf4j.api.ftp.test)
}
