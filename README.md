# DAHER-RECORDE

مسجل شاشة للألعاب على أندرويد 5.0 (API 21) والأحدث، مكتوب بـ Kotlin.

## الميزات

- تسجيل الشاشة بـ MediaProjection، بجودة من 360p إلى 1440p ومن 24 إلى 120 إطارًا، حسب قدرة الشاشة والجهاز.
- صوت الميكروفون، وصوت اللعبة (أندرويد 10 أو أحدث)، أو الاثنان معًا.
- إيقاف مؤقت واستئناف وإيقاف من أزرار عائمة أو من الإشعار أو من التطبيق.
- الحفظ في `Movies/DAHER RECORDER`.
- قسم «فيديوهاتي»: صور مصغرة، وتشغيل داخل التطبيق، وتغيير الاسم والحذف والمشاركة والترتيب.
- واجهة بالعربية والإنجليزية.

بعض الألعاب والتطبيقات تمنع تسجيل صوتها أو شاشتها، وأندرويد لا يسمح بتجاوز ذلك.

## البناء

يحتاج JDK 17 وAndroid SDK 35.

```
./gradlew assembleDebug              # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest          # اختبارات بدون جهاز
./gradlew connectedDebugAndroidTest  # تسجيل حقيقي على هاتف أو محاكي متصل
```

## هيكل المشروع

كل ملفات Kotlin في `app/src/main/java/com/daher/recorder`، ويجب أن ينتهي اسم كل ملف بـ `.kt` بالضبط. أي ملف باسم مختلف يتجاهله المترجم، ولذلك يوقف Gradle البناء إذا وجد ملفًا كهذا.

| الملف | الوظيفة |
| --- | --- |
| `MainActivity.kt` | الواجهة والأذونات |
| `ScreenRecordService.kt` | خدمة التسجيل والإشعار |
| `OverlayControls.kt` | الأزرار العائمة |
| `ScreenRecorder.kt` | جلسة التسجيل |
| `VideoEncoder.kt` و`AudioPipeline.kt` | ترميز الصورة والصوت |
| `VideosActivity.kt` و`PlayerActivity.kt` | قسم فيديوهاتي ومشغل الفيديو |
| `VideoLibrary.kt` | قراءة الفيديوهات وتغيير أسمائها وحذفها |
| `MuxerSink.kt` و`OutputStore.kt` | كتابة ملف MP4 وحفظه |
