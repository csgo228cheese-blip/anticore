package dev.serverdev.vision.anticore.packet;

/**
 * Marks packets AntiCore sends itself (visibility resends), so its own chunk
 * listener does not cache the masked column as if it were real terrain.
 */
public final class PacketGuard {
    public static final ThreadLocal<Boolean> SELF_SEND = ThreadLocal.withInitial(() -> false);

    private PacketGuard() {
    }
}