plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
layout.buildDirectory.set(rootProject.layout.projectDirectory.dir(".local/app-build"))
android {
    namespace = "org.dom.iimodeli.app"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "org.dom.iimodeli"
        minSdk = 29
        targetSdk = 37
        versionCode = 7
        versionName = "0.4.3"
    }
    buildFeatures { compose = true; buildConfig = true }
    bundle { language { enableSplit = false } }
    signingConfigs.getByName("debug") {
        storeFile = rootProject.file(".local/keys/gui-debug.p12")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint { abortOnError = true }
    if (providers.gradleProperty("stage4Fixtures").orNull == "true") {
        sourceSets["debug"].res.setSrcDirs(listOf(rootProject.file(".local/stage4/fixture-res")))
    }
    buildTypes {
        debug { manifestPlaceholders["fixtureCleartext"] = "true" }
        release { manifestPlaceholders["fixtureCleartext"] = "false"; isMinifyEnabled = false }
    }
}
val ktlint by configurations.creating
dependencies { ktlint("com.pinterest.ktlint:ktlint-cli:1.8.0") }
tasks.register<JavaExec>("format") { classpath = ktlint; mainClass = "com.pinterest.ktlint.Main"; args("--format", "src/**/*.kt") }
tasks.register<JavaExec>("lintCode") { classpath = ktlint; mainClass = "com.pinterest.ktlint.Main"; args("src/**/*.kt") }
tasks.named("check") { dependsOn("lintCode") }
val prepareDebugKey by tasks.registering(Exec::class) {
    val key = rootProject.file(".local/keys/gui-debug.p12")
    onlyIf { !key.exists() }
    doFirst { key.parentFile.mkdirs() }
    commandLine("keytool", "-genkeypair", "-keystore", key, "-storepass", "android", "-keypass", "android", "-alias", "androiddebugkey", "-dname", "CN=IImodeli Local Debug", "-keyalg", "RSA", "-validity", "3650")
}
tasks.named("preBuild") { dependsOn(prepareDebugKey) }
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
dependencies {
    implementation(project(":android-provider"))
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
}
