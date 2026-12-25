plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.robokidz.rclink"
    compileSdk = 37

    defaultConfig {
        // Android 9, so the module can be added to older apps without raising their minimum.
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
