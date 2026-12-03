-keep class com.formbricks.android.DataBinderMapperImpl { *; }
-keep class com.formbricks.android.Formbricks { *; }
-keep class com.formbricks.android.helper.FormbricksConfig { *; }
-keep class com.formbricks.android.model.error.SDKError { *; }
-keep class com.formbricks.android.model.user.AttributeValue { *; }
-keep class com.formbricks.android.model.user.AttributeValue$* { *; }
-keep interface com.formbricks.android.FormbricksCallback { *; }
# SDK Core's hidden WebView calls back into the SDK through a @JavascriptInterface method.
-keepclassmembers class com.formbricks.android.** {
    @android.webkit.JavascriptInterface <methods>;
}
