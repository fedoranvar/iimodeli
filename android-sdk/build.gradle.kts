plugins {
    kotlin("jvm")
    `java-library`
    `maven-publish`
}
kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}
val androidJar = providers.gradleProperty("androidJar")
dependencies {
    api(project(":core"))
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
tasks.register<Zip>("aar") {
    dependsOn("jar")
    archiveExtension = "aar"
    destinationDirectory.set(rootProject.layout.projectDirectory.dir(".local/artifacts"))
    from(tasks.jar) { rename { "classes.jar" } }
    from("src/main/AndroidManifest.xml")
}
tasks.register<Copy>("runtimeJars") {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("runtime"))
}

// Versioned consumer artifacts; the manager application and its runtime are not dependencies.
group = "org.dom.iimodeli"
version = "0.5.0"
publishing {
    publications {
        create<MavenPublication>("sdk") {
            from(components["java"])
            artifact(tasks.named("aar"))
        }
    }
    repositories { maven { name = "sdk"; url = uri(rootProject.layout.projectDirectory.dir(".local/sdk-repository")) } }
}
