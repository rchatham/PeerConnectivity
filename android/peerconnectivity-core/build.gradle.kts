plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
}

kotlin {
    // Android's desugared runtime reads Java 11 bytecode on every supported API level.
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
    explicitApi()
}

tasks.withType<JavaCompile>().configureEach { options.release.set(11) }

dependencies {
    // Only the pre-shared-key mode needs BouncyCastle: no Android JSSE provider offers TLS-PSK.
    api(libs.bctls)
    api(libs.bcprov)
    // Android ships org.json; plain-JVM users and tests bring their own.
    compileOnly(libs.org.json)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.bcpkix)
}

tasks.test {
    // Shared golden vectors live at the repository root.
    systemProperty("peerconnectivity.vectors", rootProject.file("../interop/vectors.json").absolutePath)
}
