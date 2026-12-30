plugins {
    id("com.android.library")
    kotlin("android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    description = "VLXX (vlxx.luxe) - phim người lớn; API server trực tiếp, HLS proxy sửa segment BMP/PNG ngụy trang. Không tích hợp AutoSub."
    authors = listOf("silentmist3590")
    status = 1
    version = 1
    tvTypes = listOf("Movie", "NSFW")
    requiresResources = false
    language = "vi"
    iconUrl = "https://vlxx.luxe/favicon.ico"
}

android {
    namespace = "com.lagradost.vlxx"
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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Required by VLXXProvider: withContext, Dispatchers and CancellationException.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
