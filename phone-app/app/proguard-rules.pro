-keepattributes *Annotation*
-keep public class com.gabruus.tvremote.MainActivity { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn android.os.**
