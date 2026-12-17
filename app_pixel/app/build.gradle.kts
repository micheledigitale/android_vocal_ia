plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// In CI ogni compilazione ha un numero più alto: `adb install -r` aggiorna
// sempre senza dover disinstallare.
val numeroBuild = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0

android {
    namespace = "it.assistente.vocale"
    compileSdk = 35

    defaultConfig {
        applicationId = "it.assistente.vocale"
        minSdk = 29
        targetSdk = 35
        versionCode = 100 + numeroBuild
        versionName = "1.0.$numeroBuild"
    }

    // Firma sempre con la stessa chiave, così gli aggiornamenti si installano
    // sopra la versione precedente. Vedi app_pixel/firma/LEGGIMI.md.
    signingConfigs {
        create("assistente") {
            storeFile = file(System.getenv("FIRMA_FILE") ?: "../firma/assistente.jks")
            storePassword = System.getenv("FIRMA_PASSWORD") ?: "assistente"
            keyAlias = System.getenv("FIRMA_ALIAS") ?: "assistente"
            keyPassword = System.getenv("FIRMA_PASSWORD") ?: "assistente"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("assistente")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("assistente")
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
