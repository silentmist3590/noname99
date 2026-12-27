import java.util.Properties

plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    description = "FullXCinema (fullxcinema.com) — RetroTube MP4/HLS, DoH/Relay/Proxy vượt chặn, phụ đề OpenSubtitles/SubDL/Wyzie/SubtitleCat + dịch Groq LLM."
    authors = listOf("silentmist3590")
    status = 1
    version = 1
    tvTypes = listOf("Movie", "NSFW")
    requiresResources = false
    language = "vi"
    iconUrl = "https://www.google.com/s2/favicons?domain=fullxcinema.com&sz=%size%"
}

fun secret(name: String): String {
    System.getenv(name)?.let { if (it.isNotBlank()) return it }
    val localProps = Properties()
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { localProps.load(it) }
    return localProps.getProperty(name, "")
}

android {
    namespace = "com.lagradost.fullxcinema"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        buildConfigField("String", "GROQ_API_KEY", "\"${secret("GROQ_API_KEY")}\"")
        buildConfigField("String", "OPENSUBTITLES_API_KEY", "\"${secret("OPENSUBTITLES_API_KEY")}\"")
        buildConfigField("String", "SUBDL_API_KEY", "\"${secret("SUBDL_API_KEY")}\"")
        buildConfigField("String", "WYZIE_API_KEY", "\"${secret("WYZIE_API_KEY")}\"")
        buildConfigField("String", "TMDB_API_KEY", "\"${secret("TMDB_API_KEY")}\"")
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

dependencies {
    compileOnly("com.github.recloudstream:cloudstream:-SNAPSHOT")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
