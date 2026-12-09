# kotlinx.serialization: @Serializable 클래스의 serializer 유지
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers @kotlinx.serialization.Serializable class dev.seo1.canister.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class dev.seo1.canister.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.seo1.canister.**$$serializer { *; }

# OkHttp
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ML Kit(구글 코드 스캐너)는 초기화할 때 각 Registrar 클래스를 이름으로 찾아 기본 생성자로 만든다.
# R8이 이 생성자를 지우면 스캐너가 열리지 않는다(NoSuchMethodException: ...Registrar.<init>).
-keep class com.google.mlkit.** implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-keep class com.google.mlkit.common.internal.** { <init>(); }
-keep class com.google.mlkit.vision.common.internal.** { <init>(); }
