plugins {
    id("com.android.application")
}

android {
    namespace = "br.capturasrt"
    compileSdk = 37

    defaultConfig {
        applicationId = "br.capturasrt"
        minSdk = 24
        targetSdk = 33
        versionCode = 2
        versionName = "1.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        // chave criada pela Action e guardada em cache, para um APK novo atualizar o antigo
        val keystore = rootProject.file("debug.keystore")
        if (keystore.exists()) {
            getByName("debug") {
                storeFile = keystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation("com.github.pedroSG94.RootEncoder:library:2.8.2")
    implementation("com.herohan:UVCAndroid:1.0.13")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
