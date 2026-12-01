# Keep ZXing barcode scanner activity and views
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }

# Keep OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep Android components declared in AndroidManifest.xml
-keep class local.codex.remote.MainActivity { *; }
-keep class local.codex.remote.PairingScannerActivity { *; }
-keep class local.codex.remote.BackgroundConnectionService { *; }
-keep class local.codex.remote.NotificationActionReceiver { *; }
-keep class local.codex.remote.CameraCapture$ImageFileProvider { *; }
-keep class local.codex.remote.ui.chat.SessionExportProvider { *; }
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
