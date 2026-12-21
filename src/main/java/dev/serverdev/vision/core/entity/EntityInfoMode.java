package dev.serverdev.vision.core.entity;

/** How entity information is delivered to one observer. */
public enum EntityInfoMode {
    /** Real packet values pass unchanged (non-player visible target). */
    PASS,
    /** Target is visible, but sensitive values are replaced with decoys. */
    SPOOF,
    /** Body only: sensitive values are stripped or neutralised. */
    STRIPPED,
    /** Client must not receive any information about the entity. */
    HIDDEN
}
