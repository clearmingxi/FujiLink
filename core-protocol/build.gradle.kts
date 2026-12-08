plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(libs.versions.jvm.get().toInt())
}

dependencies {
    implementation(libs.coroutines.core)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.coroutines.test)
}
