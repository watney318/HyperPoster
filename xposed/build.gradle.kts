plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.hyper.poster.xposed"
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
    compileOnly(libs.libxposed.api)
    implementation(project(":ipc"))
    implementation(libs.hiddenapibypass)
}
