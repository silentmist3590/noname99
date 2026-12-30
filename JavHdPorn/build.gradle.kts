version = 11

cloudstream {
    description = "JavHdPorn - DoH/Relay/Proxy + WebView vượt Cloudflare (không kèm phụ đề tự động)."
    authors = listOf("silentmist3590")
    status = 1
    tvTypes = listOf("NSFW", "Movie")
    requiresResources = false
    language = "en"
    iconUrl = "https://www.google.com/s2/favicons?domain=javhdporn.net&sz=%size%"
}

android {
    namespace = "com.lagradost.javhdporn"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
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
