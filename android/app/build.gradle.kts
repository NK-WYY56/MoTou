plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.carplay.siqirelay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.nkwyy56.motou"
        minSdk = 26
        targetSdk = 34
        versionCode = 26
        versionName = "1.1.2-beta3"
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

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
}
