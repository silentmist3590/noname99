import com.lagradost.cloudstream3.gradle.CloudstreamExtension

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lagradost.fullxcinema"
    compileSdk = 34

    defaultConfig {
        minSdk = 21
        targetSdk = 34
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {
    // Cloudstream stub – phiên bản pre-release tương thích 4.5.2
    compileOnly("com.lagradost:cloudstream3:pre-release")
    implementation("org.jsoup:jsoup:1.17.2")
}

cloudstream {
    description = "FullXCinema – chỉ lấy danh sách phim (không phát video)"
    language = "en"
    status = 1 // 1 = OK (theo CloudstreamExtension)[reference:2]
    tvTypes = listOf("Movie")
    version = 1
    iconUrl = "https://www.google.com/s2/favicons?domain=fullxcinema.cc&sz=%size%"
}
