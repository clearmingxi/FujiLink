plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(libs.versions.jvm.get().toInt())
    target.compilations.named("testFixtures") {
        associateWith(target.compilations.getByName("main"))
    }
}

dependencies {
    implementation(libs.coroutines.core)
    testFixturesImplementation(libs.kotlin.test.junit)
    testFixturesImplementation(libs.coroutines.core)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.coroutines.test)
}
