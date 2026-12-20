plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}
android {
    namespace = "com.inkvault.core.data"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    defaultConfig { minSdk = libs.versions.minSdk.get().toInt() }
    ksp { arg("room.schemaLocation", "$projectDir/schemas") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlin { jvmToolchain(21) }
    // Robolectric needs android.jar resources to stand up a real SQLite under the JVM.
    testOptions { unitTests { isIncludeAndroidResources = true } }
}
dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:gpu"))
    // Reading history is stored here and shaped there: PageSettled is the domain type,
    // and :core:stats is plain Kotlin/JVM so this costs no Android dependency.
    implementation(project(":core:stats"))
    implementation(project(":core:scan"))
    // NaturalOrder, for the auto-advance lookup's filename ordering (§5.2).
    implementation(project(":source:api"))
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.datastore.preferences)
    implementation(libs.datastore.core)   // Phase 4: ReplaceFileCorruptionHandler for LastBookStore
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.kotlinx.coroutines.android)

    // Room on the JVM via Robolectric: DAO and migration tests without a device.
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.room.testing)
    testImplementation(libs.kotlinx.coroutines.test)
}
