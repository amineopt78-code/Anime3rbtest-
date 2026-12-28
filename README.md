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

## المصادر (AnimeWitcher / Anime3rb / Witanime)

لوحة «المصادر» في أعلى الشاشة الرئيسية تتيح اختيار أحد ثلاثة مزوّدات مستقلة والبحث وعرض التفاصيل وقائمة الحلقات وروابط التشغيل. الكود في `app/src/main/java/com/amine/anime3rbtest/sources/`:

- `AnimeSource.kt`: العقد المشترك (`search` / `details` / `links`) وسجل المصادر.
- `SourceHttp.kt`: عميل HTTPS صغير لكل مزوّد (كوكيز مستقلة، تحقق TLS قياسي).
- `AnimeWitcherSource.kt` و`Anime3rbSource.kt` و`WitanimeSource.kt`: كل مزوّد في ملف.
- `SourcesPanel.kt`: الواجهة والمشغّل (ExoPlayer للروابط المباشرة وHLS، وWebView لصفحات التضمين).

المنطق مكتوب من جديد اعتمادًا على آلية عمل المزوّدات في [Abodabodd/re-3arabi](https://github.com/Abodabodd/re-3arabi) دون نسخ مكتبة CloudStream. المستودع المرجعي بلا ملف ترخيص، لذلك لم يُنسخ منه كود حرفيًا.

حدود مقصودة:
- لا يحاول التطبيق تجاوز تحدّي Cloudflare أو أي حماية؛ المصدر المحمي يظهر برسالة واضحة.
- لا تُفك قيود الجودات المخصصة للمشتركين (premium) في Anime3rb.
- Witanime يحدّ الطلبات (HTTP 429): يتوقف الجلب عند أول 429 ويعرض ما نجح فقط.
- Witanime يغيّر نطاقه كثيرًا: عدّل `BASE_URL` في `WitanimeSource.kt` عند انتقاله.
- لا توجد مستخرجات خاصة بالمضيفين (Mega وVidea وغيرها)؛ تُفتح صفحاتها في WebView ولا تُحسب «تشغيلًا مؤكدًا».

## البناء

يتطلب JDK 17 و Gradle 8.9:
```bash
gradle :app:assembleDebug
```


## اختبار تشغيل MP4 من ZIP عبر HTTP Range

أُضيفت لوحة اختبار مستقلة داخل التطبيق لاختبار ملف ZIP يملكه المستخدم أو لديه إذن باستخدامه:

1. تقرأ صفحة مشاركة MediaFire وتستخرج رابط التنزيل العام الظاهر فقط؛ لا يوجد تجاوز CAPTCHA أو أي حماية.
2. تطلب آخر 65,557 بايت من ZIP عبر HTTP Range وتقرأ EOCD والفهرس المركزي.
3. تحدد أول MP4 وتقرأ ترويساته المحلية.
4. تتحقق من أن MediaFire يعيد HTTP 206 وContent-Range متطابقًا، وأن حجم الأرشيف لا يتغير بين الطلبات.
5. لا يبدأ التشغيل إلا إذا كانت طريقة ضغط MP4 هي STORE (method 0)؛ أما DEFLATE (method 8) فيظهر تقريرًا دون تنزيل الفيديو.
6. ينشئ التطبيق وسيط HTTP محليًا على 127.0.0.1، ويحوّل طلبات Media3 ExoPlayer إلى طلبات Range على ملف ZIP الأصلي.

**قيود النسخة التجريبية:** لا تدعم ZIP64 أو الأرشيفات متعددة الأجزاء أو التشفير. تحتاج إلى رابط تنزيل عام يقبل Range. لا يتم حفظ ZIP أو MP4 كاملًا على الهاتف؛ تُنقل فقط الأجزاء المطلوبة للتشغيل. إذا انتهت صلاحية رابط MediaFire أو تغيّر الملف أثناء التشغيل فقد يتوقف البث. هذه آلية اختبار داخل الهاتف وليست رابط بث عامًا للإنترنت.
