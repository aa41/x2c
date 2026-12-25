# Applied automatically by R8 in every host that depends on x2c-runtime.
# The runtime finds generated modules of normal AARs by class name; nothing references them statically.
-keep class **.X2cModule {
    public static void init(android.content.Context);
}
-keep class **.x2c.X2cModuleBootstrap {
    public static java.lang.String initialize(android.content.Context);
}
