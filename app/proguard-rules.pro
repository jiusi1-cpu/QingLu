# Place internal classes in a common package. Component and XML class names are kept.
-repackageclasses

-assumenosideeffects class android.util.Log {
    public static int v(java.lang.String, java.lang.String);
    public static int v(java.lang.String, java.lang.String, java.lang.Throwable);
    public static int d(java.lang.String, java.lang.String);
    public static int d(java.lang.String, java.lang.String, java.lang.Throwable);
    public static int i(java.lang.String, java.lang.String);
    public static int i(java.lang.String, java.lang.String, java.lang.Throwable);
}

# Match compiler-generated assertions only. Explicit checkNotNull calls keep their behavior.
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
}

# Instantiated by the platform LayoutInflater.
-keep class com.literec.OverlayTouchView {
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keep class com.literec.FloatingRecorderFace {
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keep class com.literec.AuroraBackgroundView {
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keep class com.literec.GlassSegmentedControl {
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keep class com.literec.GlassRecordButton {
    public <init>(android.content.Context, android.util.AttributeSet);
}
