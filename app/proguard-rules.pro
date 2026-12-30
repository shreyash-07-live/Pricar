# Keep JavaScript bridge methods exposed to the offline cockpit WebView
-keepclassmembers class com.cockpit.launcher.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
