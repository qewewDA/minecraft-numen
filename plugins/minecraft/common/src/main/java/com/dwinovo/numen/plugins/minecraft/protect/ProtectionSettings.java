package com.dwinovo.numen.plugins.minecraft.protect;

/** 服主可在运行时调整重生点保护。手工划定的区域不受影响。 */
public final class ProtectionSettings {
    private static final ProtectionSettings INSTANCE = new ProtectionSettings();

    public static ProtectionSettings get() {
        return INSTANCE;
    }

    private ProtectionSettings() {}

    public boolean protectOwnerBedArea = true;
    public int protectOwnerBedRadius = ProtectedZone.DEFAULT_RADIUS;

    int bedRadius() {
        return protectOwnerBedArea ? Math.max(0, Math.min(ProtectedZone.MAX_RADIUS, protectOwnerBedRadius)) : 0;
    }
}
