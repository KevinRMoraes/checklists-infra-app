// App "Checklists Unifique" (28/12/2026) — casca Android que roda os checklists do Gestão Infra com câmera,
// fotos, PDF e compartilhar liberados (o visualizador do WhatsApp bloqueia tudo isso).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Número da versão: o GitHub passa o nº da execução (-PversionCode=N). Sempre crescente = instala por cima.
val codigoVersao = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1

android {
    namespace = "br.com.unifique.checklists"
    compileSdk = 35

    defaultConfig {
        applicationId = "br.com.unifique.checklists"
        minSdk = 29            // Android 10+ (A15/A16/A17/S26 estão muito acima)
        targetSdk = 35
        versionCode = codigoVersao
        versionName = "1.0.$codigoVersao"
    }

    // Assinatura: a MESMA chave em toda versão (senão o Android não deixa instalar por cima).
    // A chave vem dos segredos do repositório (ver .github/workflows e LEIA-ME.md).
    signingConfigs {
        create("release") {
            val arquivo = file("chave.jks")
            if (arquivo.exists()) {
                storeFile = arquivo
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "unifique"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.media3:media3-transformer:1.4.1")   // reduz os vídeos antes de enviar
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")
    implementation("androidx.work:work-runtime:2.9.1")      // fila de envio dos relatórios com o app fechado
}
