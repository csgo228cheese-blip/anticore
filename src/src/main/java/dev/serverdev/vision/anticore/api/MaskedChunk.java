package dev.serverdev.vision.anticore.api;

import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;

/**
 * Result of one mask layer. Returning the input instances means "unchanged".
 */
public record MaskedChunk(Column column, LightData light) {
}