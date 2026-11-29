plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.personal.adskipper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.personal.adskipper"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
}

// TẠM THỜI: đóng gói APK FlickJoy vào artifact hiện có để cài thử trên máy.
// Sẽ hoàn nguyên sau khi cài xong.
afterEvaluate {
    tasks.named("assembleDebug") {
        dependsOn(":flickjoy:assembleDebug")
        doLast {
            copy {
                from(file("../flickjoy/build/outputs/apk/debug/flickjoy-debug.apk"))
                into(file("build/outputs/apk/debug"))
                rename { "app-debug.apk" }
            }
        }
    }
}
