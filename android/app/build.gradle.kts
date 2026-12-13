plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.com.realiptv.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "br.com.realiptv.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 19
        versionName = "1.1.8"
    }

    flavorDimensions += "canal"
    productFlavors {
        create("direto") { dimension = "canal"; buildConfigField("boolean", "STORE", "false") }   // site + Downloader (atualiza sozinho, Pix)
        create("loja") { dimension = "canal"; buildConfigField("boolean", "STORE", "true") }      // Google Play (atualiza pela loja)
    }

    buildTypes {
        release { isMinifyEnabled = false }   // assinado depois, fora do GitHub (a chave não fica pública)
    }
    splits { abi { isEnable = false } }
    defaultConfig { ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    val media3 = "1.5.0"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.core:core-ktx:1.13.1")
    "lojaImplementation"("com.android.billingclient:billing-ktx:7.1.1")
}
