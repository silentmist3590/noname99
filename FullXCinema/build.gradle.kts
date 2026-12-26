import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget // 1. Thêm import này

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

    // 2. Thay thế khối kotlinOptions cũ bằng khối kotlin { compilerOptions { ... } } mới
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }
}

dependencies {
    compileOnly("com.lagradost:cloudstream3:pre-release")
    implementation("org.jsoup:jsoup:1.17.2")
}

cloudstream {
    description = "FullXCinema – chỉ lấy danh sách phim (không phát video)"
    language = "en"
    status = 1
    tvTypes = listOf("Movie")
    iconUrl = "https://www.google.com/s2/favicons?domain=fullxcinema.cc&sz=%size%"
}
