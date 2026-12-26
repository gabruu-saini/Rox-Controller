-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Launcher entry points
-keep public class com.rox.controller.tv.HomeActivity { *; }
-keep public class com.rox.controller.tv.PhoneService { *; }
-keep public class com.rox.controller.tv.PhoneStarter { *; }

# Keep ADB client intact for local pairing and key injection
-keep class dev.mobile.dadb.** { *; }

-dontwarn android.os.**
-dontwarn kotlin.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn java.lang.instrument.**
