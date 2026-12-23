-keepattributes *Annotation*
-keep public class com.rox.controller.MainActivity { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn android.os.**
