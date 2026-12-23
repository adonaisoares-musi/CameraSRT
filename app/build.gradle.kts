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
        versionCode = 1
        versionName = "1.0"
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
}
