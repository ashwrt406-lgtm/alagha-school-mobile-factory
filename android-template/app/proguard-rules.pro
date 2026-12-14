-keepattributes *Annotation*
-keep class iq.edu.alagha.schoolapp.** { *; }
-keepclassmembers class iq.edu.alagha.schoolapp.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.google.firebase.messaging.** { *; }
-dontwarn android.webkit.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
