plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.reidchatham.peerconnectivity.sample"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.reidchatham.peerconnectivity.sample"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    packaging {
        // Each BouncyCastle jar ships the same license files.
        resources.excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":peerconnectivity"))
}
