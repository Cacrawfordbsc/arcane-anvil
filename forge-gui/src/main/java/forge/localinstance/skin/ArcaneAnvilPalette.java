package forge.localinstance.skin;

/** Arcane Anvil Classic Default UI swatches. No gameplay-specific colours are overridden. */
public final class ArcaneAnvilPalette {
    private ArcaneAnvilPalette() { }

    public static boolean isDefault(String name) {
        return name != null && (name.isEmpty() || "default".equalsIgnoreCase(name));
    }

    /** Packed RGB; -1 means retain the selected skin's original colour. */
    public static int rgb(String name) {
        switch (name) {
            case "CLR_THEME": return 0x18131F;
            case "CLR_THEME2": return 0x2B2338;
            case "CLR_ZEBRA": return 0x23202E;
            case "CLR_BORDERS": return 0x78628F;
            case "CLR_HOVER": return 0x473262;
            case "CLR_ACTIVE": return 0x7545BE;
            case "CLR_INACTIVE": return 0x332C40;
            case "CLR_TEXT": return 0xEDE7F8;
            default: return -1;
        }
    }
}
