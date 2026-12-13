-keep class top.jwyihao.ledgercapture.crypto.** { *; }
-keep class top.jwyihao.ledgercapture.bridge.** { *; }
-keep class net.ankio.auto.xposed.** { *; }
-keep class net.ankio.auto.http.api.** { *; }
-keep class org.ezbook.server.** { *; }
-keep class org.bouncycastle.** { *; }
# app_process invokes this entry point by its JVM name, not through the manifest.
-keep class top.jwyihao.ledgercapture.capture.RootCaptureDaemon {
    public static void main(java.lang.String[]);
}
