import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// 署名設定: keystore.properties があれば release 鍵で署名する (リポジトリには含めない)
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// 版は version.properties に書く。ここに書くと、版を上げるたびに CI の Gradle の控えが使えなくなる (D-206)
val appVersion = Properties().apply {
    load(providers.fileContents(rootProject.layout.projectDirectory.file("version.properties")).asText.get().reader())
}

// 新しい版の確認の問い合わせ先 (#147、D-086)。-Pgiracle.updateCheckUrl=... で替えられる。空にすると機能ごと無効になる
// (e2e は偽の応答を、ベンチマークは空を渡す)。debug と nonMinifiedRelease (Baseline Profile の記録用) は常に無効
val updateCheckUrl: String = (findProperty("giracle.updateCheckUrl") as String?)
    ?: "https://api.github.com/repos/1an28/giracle-frontend-kotlin/releases/latest"
require('"' !in updateCheckUrl && '\\' !in updateCheckUrl) { "giracle.updateCheckUrl に \" と \\ は使えない" }

android {
    namespace = "com.giracle.android"
    // Compose 1.13 (BOM 2026.11.01) が 37.1 以上を求める。targetSdk は 37 のまま (D-089)
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // 持ち主 (GitHub: 1an28) の名前空間にする (D-015)。各部分は英字で始める決まりがあるので先頭に u を付ける。
        // namespace (コードのパッケージ名) は変えない。利用者には見えず、変えると差分が大きくなるだけなので。
        applicationId = "io.github.u1an28.giracle.kotlin"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersion.getProperty("versionCode").toInt()
        versionName = appVersion.getProperty("versionName")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "UPDATE_CHECK_URL", "\"$updateCheckUrl\"")
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (keystoreProps.isNotEmpty()) signingConfigs.getByName("release")
            else signingConfigs.getByName("debug")
        }
        // Baseline Profile の記録用 (#8、D-021)。配布版と同じだが難読化しない (記録したクラス名がソースと同じになる)
        create("nonMinifiedRelease") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("String", "UPDATE_CHECK_URL", "\"\"")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            buildConfigField("String", "UPDATE_CHECK_URL", "\"\"")
        }
    }

    // 同梱するライブラリの翻訳を日本語と英語だけにして APK を小さくする
    androidResources {
        localeFilters += listOf("ja", "en")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // minSdk より新しい API の呼び出しは、配布版のビルド (lintVitalRelease) で止める (D-157)。Android 8 で GIF が読めなくなっていた
    lint {
        fatal += "NewApi"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.profileinstaller)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.gif)
    implementation(libs.unifiedpush.connector)
    // 配信アプリが無い端末でも、Google Play 開発者サービス経由でサーバーの Web Push を受け取る (D-019)
    implementation(libs.unifiedpush.embedded.fcm)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// Robolectric は実行時に Android 本体の jar を自前でダウンロードするが、プロキシ環境では失敗するため、
// Gradle で取得してオフラインモードで使う。
val robolectricRuntime: Configuration = configurations.create("robolectricRuntime")
dependencies {
    robolectricRuntime("org.robolectric:android-all-instrumented:15-robolectric-14663667-2-i7")
}
// minSdk (Android 8) での確かめ用 (ImageDecodeTest、D-157)。同じ部品の 2 つの版は 1 つの Configuration に入れると片方になるので分ける
val robolectricRuntimeMinSdk: Configuration = configurations.create("robolectricRuntimeMinSdk")
dependencies {
    robolectricRuntimeMinSdk("org.robolectric:android-all-instrumented:8.0.0_r4-robolectric-r1-i7")
}
val robolectricDepsDir = layout.buildDirectory.dir("robolectric-deps")
val copyRobolectricDeps = tasks.register<Copy>("copyRobolectricDeps") {
    from(robolectricRuntime)
    from(robolectricRuntimeMinSdk)
    into(robolectricDepsDir)
}
tasks.withType<Test>().configureEach {
    dependsOn(copyRobolectricDeps)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricDepsDir.get().asFile.absolutePath)
    // 実サーバー結合テスト用の環境変数を渡す
    listOf("GIRACLE_TEST_SERVER", "GIRACLE_TEST_ADMIN_USER", "GIRACLE_TEST_ADMIN_PASS").forEach { k ->
        System.getenv(k)?.let { environment(k, it) }
    }
    // environment() は Gradle のビルドキャッシュの入力に入らない。サーバー無しで走って 8 件を飛ばした結果が、
    // サーバー有りの live-test に FROM-CACHE で使われ、「スキップされたテストがある」で落ちた (#214、D-109)。サーバーの有無だけを入力にする
    inputs.property("liveServerConfigured", System.getenv("GIRACLE_TEST_SERVER") != null)
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
