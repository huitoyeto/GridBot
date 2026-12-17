plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "gridbot.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ytg.gridbot"
        minSdk = 30          // 접근성 화면 캡처(takeScreenshot)는 안드로이드 11 이상
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // 고정 서명키: 빌드마다 서명이 바뀌면 업데이트 설치가 막히므로 저장소에 둔 키를 사용
    signingConfigs {
        getByName("debug") {
            storeFile = file("gridbot-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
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
    kotlinOptions {
        jvmTarget = "17"
    }
}
