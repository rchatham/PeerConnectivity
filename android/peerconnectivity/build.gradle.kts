plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.reidchatham.peerconnectivity.android"
    compileSdk = 35

    defaultConfig {
        // L2CAP channels for the planned Bluetooth link also need API 29.
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":peerconnectivity-core"))
}
