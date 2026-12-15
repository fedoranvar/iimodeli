plugins {
    kotlin("jvm")
    `java-library`
}
kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
val androidJar = providers.gradleProperty("androidJar")
dependencies {
    api(project(":android-sdk"))
    compileOnly(files(androidJar))
}
val ktlint by configurations.creating
dependencies { ktlint("com.pinterest.ktlint:ktlint-cli:1.8.0") }
tasks.register<JavaExec>("lint") {
    classpath = ktlint
    mainClass = "com.pinterest.ktlint.Main"
    args("src/**/*.kt")
}
tasks.register<JavaExec>("format") {
    classpath = ktlint
    mainClass = "com.pinterest.ktlint.Main"
    args("--format", "src/**/*.kt")
}
tasks.named("check") { dependsOn("lint") }
// Explicit Android SDK input. No SDK discovery from consumers, and no SDK downloads.
tasks.compileKotlin { doFirst { require(androidJar.isPresent) { "Pass -PandroidJar=/absolute/sdk/platforms/android-37.0/android.jar" } } }
