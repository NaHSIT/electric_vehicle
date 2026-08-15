import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    // 本机私密配置放在 app/local-secrets.properties，不进入源码仓库。
    // 命令行 -P 参数优先级更高，方便 CI/CD 覆盖本地配置。
    val localSecrets = Properties().apply {
        val file = rootProject.file("local-secrets.properties")
        if (file.isFile) file.inputStream().use { load(it) }
    }
    fun secret(name: String): String? =
        providers.gradleProperty(name).orNull ?: localSecrets.getProperty(name)

    val remoteApiBaseUrl = secret("remoteApiBaseUrl") ?: "http://10.0.2.2:5012"
    val remoteApiToken = secret("remoteApiToken") ?: ""
    val baiduMapAndroidAk = secret("baiduMapAndroidAk") ?: ""
    namespace = "com.example.electroic"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.example.electroic"
        minSdk = 24
        targetSdk = 36
        versionCode = 25
        versionName = "2.2.3"
        manifestPlaceholders["BAIDU_MAP_ANDROID_AK"] = baiduMapAndroidAk

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    val releaseStoreFile = secret("releaseStoreFile")
    val releaseStorePassword = secret("releaseStorePassword")
    val releaseKeyAlias = secret("releaseKeyAlias")
    val releaseKeyPassword = secret("releaseKeyPassword")
    if (releaseStoreFile != null && releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(releaseStoreFile)
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }
    buildTypes {
        debug {
            buildConfigField("boolean", "DEMO_MODE", "true")
            buildConfigField("String", "REMOTE_COMMAND_BASE_URL", "\"$remoteApiBaseUrl\"")
            buildConfigField("String", "REMOTE_API_TOKEN", "\"$remoteApiToken\"")
            buildConfigField("String", "BAIDU_MAP_ANDROID_AK", "\"$baiduMapAndroidAk\"")
        }
        release {
            if (signingConfigs.names.contains("release")) signingConfig = signingConfigs.getByName("release")
            buildConfigField("boolean", "DEMO_MODE", "false")
            buildConfigField("String", "REMOTE_COMMAND_BASE_URL", "\"$remoteApiBaseUrl\"")
            buildConfigField("String", "REMOTE_API_TOKEN", "\"$remoteApiToken\"")
            buildConfigField("String", "BAIDU_MAP_ANDROID_AK", "\"$baiduMapAndroidAk\"")
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation("io.github.sceneview:sceneview:4.25.0")
    implementation("io.github.sceneview:sceneview-core:4.25.0")
    implementation("io.github.sceneview:sceneview-core-android:4.25.0")
    implementation("dev.romainguy:kotlin-math:1.8.0")
    implementation("com.baidu.lbsyun:BaiduMapSDK_Map:7.6.4")
    implementation("com.google.android.filament:filament-android:1.72.1")
    implementation("com.google.android.filament:gltfio-android:1.72.1")
    implementation("com.google.android.filament:filament-utils-android:1.72.1")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
