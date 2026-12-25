-keepattributes LineNumberTable,SourceFile,Exceptions,Signature,Deprecated,*Annotation*,InnerClasses,EnclosingMethod

-dontwarn io.github.libxposed.api.**

-keep class com.virtualstage.daemon.StageDaemon {
    public static void main(java.lang.String[]);
    <methods>;
}

-keep class com.virtualstage.daemon.StageUserService {
    public <init>(...);
    <methods>;
}
-keep class com.virtualstage.daemon.IStageUserService** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

-keep class com.virtualstage.model.** { *; }
-keep class com.virtualstage.util.SuHelper { *; }
-keep class com.virtualstage.ui.MainViewModel {
    public <init>(android.app.Application);
}
-keep class com.virtualstage.receiver.BootCompletedReceiver { *; }

-dontwarn androidx.compose.**
