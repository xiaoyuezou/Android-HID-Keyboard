package dev.openhid.keyboard;

/** Formats raw NFC tag identifiers without changing the tag data. */
public final class UidFormatter {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private UidFormatter() {
    }

    public static String format(byte[] uid, boolean reverseBytes) {
        if (uid == null || uid.length == 0) {
            throw new IllegalArgumentException("标签 UID 为空");
        }
        char[] result = new char[uid.length * 2];
        for (int i = 0; i < uid.length; i++) {
            int source = reverseBytes ? uid.length - 1 - i : i;
            int value = uid[source] & 0xff;
            result[i * 2] = HEX[value >>> 4];
            result[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(result);
    }
}
