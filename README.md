# Anime3rb Test

تطبيق Android تجريبي مستقل لدراسة صفحات Anime3rb وتخزين بيانات الاختبار في Firebase Firestore، بعيداً عن مشروع AnimeHub الأساسي.

## Firestore schema

المسار المستخدم يحاكي بنية Anime Witcher:
`anime_list/{animeId}/episodes/{episodeId}/servers/{serverId}`

وثيقة الحلقة تخزن: `animeId`, `episodeId`, `title`, `description`, `updatedAt`.

وثيقة السيرفر `anime3rb` تخزن: `name: "AR"`, `source: "anime3rb"`, `link` (صفحة الحلقة فقط), `quality`, `iframeUrls`, `updatedAt`.

## تفعيل Firebase

1. أنشئ مشروع Firebase مستقل للاختبار.
2. أضف تطبيق Android بالمعرّف `com.amine.anime3rbtest`.
3. نزّل `google-services.json` وضعه في `app/google-services.json`.
4. فعّل Cloud Firestore وأنشئ قاعدة البيانات.
5. فعّل Anonymous sign-in من Authentication > Sign-in method.
6. انشر قواعد `firestore.rules` بعد مراجعتها. القواعد الحالية تشترط تسجيل دخول Firebase، والتطبيق يستخدم تسجيل الدخول المجهول.

**مهم:** لم نضف ملف إعداد Firebase لأنه خاص بمشروعك ولم يصلنا بعد. لذلك كود Firestore جاهز، لكن الاتصال الفعلي لن يعمل قبل إضافة الملف وإعداد الخدمة.

## البناء

يتطلب JDK 17 و Gradle 8.9:
```bash
gradle :app:assembleDebug
```
