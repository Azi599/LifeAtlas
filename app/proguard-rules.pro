# Life Atlas R8 / ProGuard 规则（开启代码压缩优化与去调试构建）

# 保留异常堆栈中的行号与源文件名，便于排查问题
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# 保留全部枚举名称与 valueOf/values（ChatAnalysisCard / ExploreData / ChatAttachment 等反序列化必需）
-keep enum com.lifeatlas.app.** {
    *;
}
-keepclassmembers enum com.lifeatlas.app.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 保留所有 Serializable 数据类（Compose rememberSaveable / Bundle 状态恢复必需）
-keep class com.lifeatlas.app.** implements java.io.Serializable {
    *;
}
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# 保留 AndroidViewModel 构造函数（ViewModelProvider 反射构造 AtlasModel 必需）
-keep class com.lifeatlas.app.AtlasModel {
    public <init>(android.app.Application);
}

# 显式保留 Android 四大组件与桌面小组件
-keep public class com.lifeatlas.app.MainActivity { *; }
-keep public class com.lifeatlas.app.ReminderAlarmActivity { *; }
-keep public class com.lifeatlas.app.ReminderReceiver { *; }
-keep public class com.lifeatlas.app.TimerActionReceiver { *; }
-keep public class com.lifeatlas.app.AtlasQuickWidgetProvider { *; }
-keep public class com.lifeatlas.app.ReminderAlarmService { *; }
-keep public class com.lifeatlas.app.OAuthKeepAliveService { *; }

# 保留 Compose 与 Coroutines 运行时安全
-dontwarn kotlinx.coroutines.**
-dontwarn androidx.compose.**
-dontwarn org.json.**
