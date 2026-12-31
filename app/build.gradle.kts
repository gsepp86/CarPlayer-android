import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.carplayer.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.carplayer.app"
        minSdk = 21
        targetSdk = 34
        versionCode = 44
        versionName = "3.23"
    }

    signingConfigs {
        create("release") {
            // Chiave e password NON stanno nel repository: in CI arrivano
            // dai secret GitHub Actions (variabili ambiente), in locale da
            // keystore.properties nella radice del progetto (mai versionato,
            // vedi README). Stessa chiave di sempre: la firma non cambia.
            val props = Properties()
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) propsFile.inputStream().use { props.load(it) }
            fun segreto(env: String, prop: String): String? =
                System.getenv(env) ?: props.getProperty(prop)
            val store = segreto("KEYSTORE_FILE", "storeFile")
            if (store != null) storeFile = file(store)
            storePassword = segreto("KEYSTORE_PASSWORD", "storePassword")
            keyAlias = segreto("KEY_ALIAS", "keyAlias")
            keyPassword = segreto("KEY_PASSWORD", "keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // ExoPlayer (Media3): decodifica e uscita audio su thread propri.
    // Sostituisce il vecchio motore PCM scritto a mano, che bloccava l'interfaccia.
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    // FileProvider per dare l'APK nuovo al programma di installazione di Android
    implementation("androidx.core:core:1.13.1")
}
