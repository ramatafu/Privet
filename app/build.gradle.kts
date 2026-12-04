plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("com.google.protobuf")
}

android {
    namespace = "com.ramka.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.ramatafu.privet"
        minSdk = 26
        targetSdk = 34
        versionCode = (project.findProperty("RAMKA_VERSION_CODE") as String).toInt()
        versionName = project.findProperty("RAMKA_VERSION_NAME") as String
    }

    buildTypes {
        // КРИТИЧЕСКИ ВАЖНО: отключаем обфускацию для debug-сборки!
        // Без этого R8 ломает нативные привязки SQLCipher (ошибка mNativeHandle).
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

// Protobuf для Meshtastic (lite-режим: меньше размер и методов). .proto-файлы Meshtastic кладём в app/src/main/proto/.
// Пока там пусто, задачи generateProto идут как NO-SOURCE и ничего не качают и не генерируют.
protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:3.25.1"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":crypto"))
    implementation(project(":network"))
    implementation(project(":storage"))
    implementation(project(":data"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    // Полный набор Material Icons (Filled): Mic, AttachFile, ContentCopy и др. Версия — из compose-bom.
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")

    // Hilt для внедрения зависимостей
    implementation("com.google.dagger:hilt-android:2.51.1")
    ksp("com.google.dagger:hilt-android-compiler:2.51.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    
    
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // ИСПРАВЛЕНИЕ R-3: Прямое использование Google Tink вместо security-crypto.
    // Это обходит фатальный баг EncryptedFile, где AAD привязывается к имени файла,
    // что ломает расшифровку после любого переименования (renameTo).
    implementation("com.google.crypto.tink:tink-android:1.13.0")

    // Meshtastic Protobuf (ToRadio/FromRadio/MeshPacket и т.д.). Версия совпадает с protoc выше.
    implementation("com.google.protobuf:protobuf-javalite:3.25.1")

    testImplementation("junit:junit:4.13.2")
}