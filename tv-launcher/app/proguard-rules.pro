-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Launcher entry points
-keep public class com.rox.controller.tv.HomeActivity { *; }
-keep public class com.rox.controller.tv.PhoneService { *; }
-keep public class com.rox.controller.tv.PhoneStarter { *; }

# Keep ADB client intact for local pairing and key injection
-keep class dev.mobile.dadb.** { *; }

# Keep RecyclerView adapter/viewholder constructors used reflectively by framework/layout code
-keepclassmembers class * extends androidx.recyclerview.widget.RecyclerView$ViewHolder {
    public <init>(android.view.View);
}

-dontwarn android.os.**
-dontwarn kotlin.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn java.lang.instrument.**
