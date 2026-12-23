import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gentai.monitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gentai.monitor"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}

/*
 * The dashboard page is not copied into this project: every build packs the shared ../index.html
 * (the same file serve.js uses on the PC) into the APK's assets, so the two never drift apart.
 */
abstract class CopyDashboardPage : DefaultTask() {
    @get:InputFile
    abstract val page: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.mkdirs()
        page.get().asFile.copyTo(File(out, "index.html"), overwrite = true)
    }
}

androidComponents {
    onVariants { variant ->
        val task = tasks.register<CopyDashboardPage>("copy${variant.name.replaceFirstChar { it.uppercase() }}DashboardPage") {
            page.set(rootProject.file("../index.html"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, CopyDashboardPage::outputDir)
    }
}
