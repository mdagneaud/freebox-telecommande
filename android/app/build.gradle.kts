plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Numéro de version fourni par GitHub Actions (numéro du build), 1 en local.
val buildNumber = (System.getenv("VERSION_CODE") ?: "1").toInt()
val keystoreFile: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "fr.dagneaud.telecommande"
    compileSdk = 35

    defaultConfig {
        applicationId = "fr.dagneaud.telecommande"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.$buildNumber"
    }

    signingConfigs {
        create("release") {
            if (keystoreFile != null) {
                storeFile = file(keystoreFile)
                storeType = "pkcs12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "telecommande"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (keystoreFile != null) "release" else "debug")
        }
    }

    // L'interface est la même page que la version web (dossier docs/ du dépôt).
    sourceSets["main"].assets.srcDir("../../docs")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // Pas de bloc de dépendances chiffré pour Google Play dans l'APK.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}
