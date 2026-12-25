import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// بيانات التوقيع تأتي من keystore.properties (يُنشأ تلقائيًا في GitHub Actions من الأسرار، ولا يُرفع إلى المستودع)
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseKey = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "com.mwmods.transfer"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.mwmods.transfer"
        minSdk = 21
        // 34 عمدًا: الهدف 35 يفرض الرسم تحت أشرطة النظام على أندرويد 15 والواجهة لا تعالج الـ insets
        targetSdk = 34
        // لغات التطبيق: العربية والإنجليزية فقط؛ ترجمات المكتبات (appcompat وغيرها) للغات أخرى تُحذف من الـ APK
        // (resourceConfigurations هو الاسم في AGP 8.7؛ localeFilters لا يوجد إلا من 8.8)
        resourceConfigurations += listOf("ar", "en")
        versionCode = 28
        versionName = "5.10.0"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // أكبر سبب لحجم الـ APK كان مكتبة الأيقونات الموسّعة (آلاف الأيقونات لا يُستخدم منها إلا القليل) مع إيقاف التصغير.
            // R8 يزيل كل ما لا يُستخدم من الكود والمكتبات، وتصغير الموارد يزيل ما لا يُشار إليه. الأسماء تبقى كما هي (انظر proguard-rules.pro).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // بدون keystore.properties (بناء محلي للتجربة فقط) يُوقَّع بمفتاح debug؛ هذا الـ APK لا يحدّث النسخة المنشورة
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // ملفات للتصحيح والأدوات فقط، لا يقرؤها التطبيق وقت التشغيل
            excludes += "DebugProbesKt.bin"
            excludes += "/kotlin-tooling-metadata.json"
            excludes += "/META-INF/*.version"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    // شاشة البداية (Theme.SplashScreen و installSplashScreen) تأتي من هذه المكتبة
    implementation("androidx.core:core-splashscreen:1.0.1")
    // مكتبة مسح QR قد تحتاجه (سمة شاشة المسح) وهي مضافة بدون اعتمادياتها المتعدية لدعم أندرويد < 7
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") { isTransitive = false }
    implementation("com.google.zxing:core:3.3.0")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    // أيقونات Icons.Default.* بالواجهة ليست ضمن المجموعة الأساسية التي يجلبها material3
    implementation("androidx.compose.material:material-icons-extended")

    testImplementation("junit:junit:4.13.2")
}
