# Keep app_process helper invoked under root in xiaomiRear edition to resolve IActivityTaskManager transaction code
-keep class com.axonkey.mobile.RearTaskFocusProbe {
    public static void main(java.lang.String[]);
}
