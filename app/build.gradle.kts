plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.iamallofmii.pocketpcbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.iamallofmii.pocketpcbridge"
        minSdk = 21
        targetSdk = 35
        versionCode = 15
        versionName = "1.1.1"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
