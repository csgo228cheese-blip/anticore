package dev.serverdev.vision.core.ray;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Evenly distributed spherical direction sets (Fibonacci sphere).
 */
public final class RayDirections {
    private static final ConcurrentHashMap<Integer, double[]> CACHE = new ConcurrentHashMap<>();

    private RayDirections() {
    }

    /**
     * @return flat array of normalized (x, y, z) triples, length = 3 * count
     */
    public static double[] fibonacci(int count) {
        return CACHE.computeIfAbsent(count, RayDirections::build);
    }

    private static double[] build(int count) {
        double[] out = new double[count * 3];
        double golden = Math.PI * (3.0 - Math.sqrt(5.0));
        for (int i = 0; i < count; i++) {
            double y = 1.0 - (i + 0.5) * 2.0 / count;
            double r = Math.sqrt(Math.max(0.0, 1.0 - y * y));
            double theta = golden * i;
            out[i * 3] = Math.cos(theta) * r;
            out[i * 3 + 1] = y;
            out[i * 3 + 2] = Math.sin(theta) * r;
        }
        return out;
    }
}