plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.hyper.poster.renderer"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 34
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":caml-core"))
    implementation(project(":ipc"))
    implementation(libs.androidx.core.ktx)
}
