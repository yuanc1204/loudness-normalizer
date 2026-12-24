# FFmpegKit 原生层通过 JNI 反射调用回调与配置类，必须完整保留
-keep class com.antonkarpenko.ffmpegkit.** { *; }
-dontwarn com.antonkarpenko.ffmpegkit.**

# 布局 XML 中的自定义控件
-keep class com.yc.loudnorm.SegmentTimelineView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Media3 Transformer / Effect 内部可选依赖告警抑制
-dontwarn androidx.media3.**
