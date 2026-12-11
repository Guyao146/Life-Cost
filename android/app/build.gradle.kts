import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// 版本管理：升级 App 只需改这里（versionCode +1，versionName +0.1）
// 签名固定不变 → 新 APK 直接覆盖安装，数据不丢
val appVersionCode = 5
val appVersionName = "1.4"

// 签名配置（keystore 已固定在项目里，密码写在本地不入库的文件也行，个人项目直接内联）
val keystoreProperties = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.lifecost.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lifecost.app"
        minSdk = 29          // 小米 14 Ultra 出厂 Android 14，覆盖 HyperOS 全系
        targetSdk = 35       // 运行行为保持 Android 15，兼容性最稳
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file(keystoreProperties.getProperty("storeFile", "lifecost-release.keystore"))
            storePassword = keystoreProperties.getProperty("storePassword", "lifecost2026")
            keyAlias = keystoreProperties.getProperty("keyAlias", "lifecost")
            keyPassword = keystoreProperties.getProperty("keyPassword", "lifecost2026")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false   // 个人应用，关闭混淆减少出错面
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release") // debug 也用同一签名，可与 release 互覆盖
        }
    }

    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    val roomVersion = "2.7.2"
    val retrofitVersion = "3.0.0"
    val lifecycleVersion = "2.9.4"

    // Compose BOM：HyperOS 风格基于 Material 3 动态取色
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.navigation:navigation-compose:2.9.5")

    // 生命周期
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:$lifecycleVersion")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:$lifecycleVersion")

    // Room 本地数据库（离线优先的核心）
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // 网络层
    implementation("com.squareup.retrofit2:retrofit:$retrofitVersion")
    implementation("com.squareup.retrofit2:converter-kotlinx-serialization:$retrofitVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:5.2.1")

    // 协程
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // WorkManager：每日记账提醒调度
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // 安全存储（token 加密）
    implementation("androidx.security:security-crypto:1.1.0")

    testImplementation(platform("androidx.compose:compose-bom:2025.10.01"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
