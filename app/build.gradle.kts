plugins {
    id("com.android.application")
}

android {
    namespace = "com.ant1ven0m.bunkerping"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.ant1ven0m.bunkerping"
        minSdk = 26
        targetSdk = 36
        versionCode = 11
        versionName = "0.2.4"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // libmasque.so должен быть извлечён в nativeLibraryDir как исполняемый файл.
            useLegacyPackaging = true
            excludes += listOf("lib/x86/**", "lib/x86_64/**")
        }
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/DEPENDENCIES")
        }
    }

    lint {
        abortOnError = false
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("com.wgtunnel:backend:1.17.2")
    implementation("com.wgtunnel:backend-android-jni:1.17.2")
    implementation("com.wgtunnel:parser:1.17.2")
    implementation("com.wgtunnel:hevtunnel:1.17.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
