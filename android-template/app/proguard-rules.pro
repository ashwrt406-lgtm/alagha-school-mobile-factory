-keepattributes *Annotation*
-keep class iq.edu.alagha.schoolapp.** { *; }
-keepclassmembers class iq.edu.alagha.schoolapp.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn android.webkit.**
