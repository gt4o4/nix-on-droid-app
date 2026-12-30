# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in android-sdk/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

-dontobfuscate
#-renamesourcefileattribute SourceFile
#-keepattributes SourceFile,LineNumberTable

# A program of its own, which app_process and rish start by name.
-keep class com.termux.app.ShellLauncher {
    public static void main(java.lang.String[]);
    public static int run(java.lang.String[], android.os.IBinder);
}

# The services split sets it by name.
-keepclassmembers class com.termux.app.TermuxActivity {
    public static volatile java.lang.Runnable sOnUserInteraction;
}
