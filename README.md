# Transfer — نقل سريع

تطبيق أندرويد (Kotlin / Jetpack Compose) لنقل الملفات والتطبيقات بين الأجهزة.
الحزمة: `com.mwmods.transfer`

## البناء التلقائي
كل رفع (push) إلى الفرع `main` يشغّل GitHub Actions، فيبني APK موقّعًا ويضعه في **Artifacts** داخل صفحة التشغيل (Actions).

## نشر إصدار (Release)
أرفع `versionCode` و`versionName` في `app/build.gradle.kts`، ثم:

```bash
bash scripts/update-from-zip.sh --release
```

أو يدويًا:

```bash
git tag v5.8.1 && git push origin v5.8.1
```

يظهر الـ APK بعدها في صفحة **Releases**.

## التحديث من أرشيف مصدر جديد (Cloud Shell)
ارفع الأرشيف عبر Upload ثم:

```bash
cd ~/Transfer
bash scripts/update-from-zip.sh
```

يستبدل `app/src` ويحدّث رقم الإصدار ويرفع إلى GitHub.

## أسرار التوقيع (Settings ← Secrets and variables ← Actions)

| الاسم | المحتوى |
|---|---|
| `KEYSTORE_BASE64` | ملف الـ keystore بصيغة base64 |
| `KEYSTORE_PASSWORD` | كلمة سر الـ keystore |
| `KEY_ALIAS` | اسم المفتاح |
| `KEY_PASSWORD` | كلمة سر المفتاح |

> لا ترفع ملف `.keystore` إلى المستودع أبدًا، فبدونه لا يمكن تحديث التطبيق فوق النسخة المثبّتة. احتفظ بنسخة احتياطية منه خارج Cloud Shell.

## بناء محلي
Gradle 8.10.2 و JDK 17 و Android SDK 35:

```bash
gradle assembleRelease
```

بدون `keystore.properties` يُوقَّع بمفتاح debug (للتجربة فقط).
