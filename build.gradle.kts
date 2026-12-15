plugins {
    base
    kotlin("jvm") version "2.3.20" apply false
    kotlin("plugin.serialization") version "2.3.20" apply false
    id("com.android.application") version "9.1.1" apply false
    kotlin("plugin.compose") version "2.3.20" apply false
}

tasks.register<Exec>("checkDocs") {
    commandLine("python3", "scripts/check-docs.py")
}
tasks.named("check") { dependsOn("checkDocs", ":core:check", ":android-sdk:check", ":android-provider:check", ":app:check") }
tasks.named("assemble") { dependsOn(":core:assemble", ":android-sdk:aar", ":android-provider:assemble", ":app:assembleDebug") }
tasks.register("lint") { dependsOn(":core:lint", ":android-sdk:lint", ":android-provider:lint", ":app:lint") }
