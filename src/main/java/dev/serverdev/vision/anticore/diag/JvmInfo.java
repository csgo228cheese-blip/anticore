package dev.serverdev.vision.anticore.diag;

import java.lang.management.ManagementFactory;
import java.util.List;

/** Read-only JVM diagnostics for /anticore status. Never changes JVM flags. */
public final class JvmInfo {
    private JvmInfo() {
    }

    public static String describe() {
        int feature = Runtime.version().feature();
        List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
        String gc = args.contains("-XX:+UseZGC") ? "ZGC"
                : args.contains("-XX:+UseShenandoahGC") ? "Shenandoah"
                : args.contains("-XX:+UseParallelGC") ? "Parallel"
                : args.contains("-XX:+UseSerialGC") ? "Serial"
                : "G1";
        boolean compactHeaders = args.contains("-XX:+UseCompactObjectHeaders");
        return "jvm=" + feature + " gc=" + gc + " compact-headers=" + (compactHeaders ? "on" : "off");
    }
}