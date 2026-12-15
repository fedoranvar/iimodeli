plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `java-library`
    `maven-publish`
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        allWarningsAsErrors = true
    }
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}
val ktlint by configurations.creating
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
    ktlint("com.pinterest.ktlint:ktlint-cli:1.8.0")
}
tasks.test { useJUnitPlatform() }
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

// Versioned consumer artifacts; the manager application and its runtime are not dependencies.
group = "org.dom.iimodeli"
version = "0.5.0"
publishing {
    publications {
        create<MavenPublication>("sdk") { from(components["java"]) }
    }
    repositories { maven { name = "sdk"; url = uri(rootProject.layout.projectDirectory.dir(".local/sdk-repository")) } }
}
