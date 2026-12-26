import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}
cloudstream {
    description = "FullXCinema – chỉ lấy danh sách phim (không phát video)"
    language = "en"
    status = 1
    version = 4
    tvTypes = listOf("Movie")
    iconUrl = "https://www.google.com/s2/favicons?domain=fullxcinema.cc&sz=%size%"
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

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }
}

dependencies {
    // Khai báo đúng configuration mà plugin Cloudstream cung cấp
    val cloudstream by configurations
    cloudstream("com.lagradost:cloudstream3:pre-release")

    // Thư viện parse HTML (dùng cho Jsoup)
    implementation("org.jsoup:jsoup:1.17.2")
}


