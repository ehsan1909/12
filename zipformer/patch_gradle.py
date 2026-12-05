# تغییر فایل‌های Gradle برای نسخه‌ی Zipformer: حذف Vosk و افزودن Kotlin (برای کلاس‌های sherpa-onnx)
import re
r = open('build.gradle', encoding='utf-8').read()
if 'org.jetbrains.kotlin.android' not in r:
    r = r.replace("id 'com.android.application' version '8.13.0' apply false",
                  "id 'com.android.application' version '8.13.0' apply false\n    id 'org.jetbrains.kotlin.android' version '2.0.21' apply false")
open('build.gradle', 'w', encoding='utf-8').write(r)

a = open('app/build.gradle', encoding='utf-8').read()
a = a.replace("id 'com.android.application'\n", "id 'com.android.application'\n    id 'org.jetbrains.kotlin.android'\n", 1)
a = re.sub(r"dependencies \{.*\}\s*$", "dependencies {\n}\n", a, flags=re.S)
a = a.replace("    packaging {", "    kotlinOptions { jvmTarget = '1.8' }\n\n    packaging {", 1)
a = a.replace("        versionName '1.0'", "        versionName '1.0-zipformer'\n        ndk { abiFilters 'arm64-v8a', 'armeabi-v7a' }", 1)
open('app/build.gradle', 'w', encoding='utf-8').write(a)
print(a)
