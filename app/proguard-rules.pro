# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Keep WebView JavascriptInterface methods used by TubeLite bridges
-keepattributes JavascriptInterface
-keepattributes *Annotation*

-keepclassmembers class com.example.web.WebBridge {
    @android.webkit.JavascriptInterface <methods>;
}

-keepclassmembers class com.example.web.MiniPlayerBridge {
    @android.webkit.JavascriptInterface <methods>;
}

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
