-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep public class com.rox.controller.MainActivity { *; }
-keep public class com.rox.controller.BugReportProvider { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep ADB client intact for wireless provisioning and deployment
-keep class dadb.** { *; }
-keep class dev.mobile.dadb.** { *; }

-dontwarn android.os.**
-dontwarn dadb.**
-dontwarn dev.mobile.dadb.**
-dontwarn kotlin.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn java.lang.instrument.**
