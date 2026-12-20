plugins {
    id("com.android.application")
}

android {
    namespace = "dev.probe.sysuiprobe"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.probe.sysuiprobe"
        minSdk = 29
        targetSdk = 34
        versionCode = 13
        versionName = "13.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    compileOnly(project(":xposedstub"))
}
