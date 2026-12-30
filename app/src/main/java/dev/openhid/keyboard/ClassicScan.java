package dev.openhid.keyboard;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntUnaryOperator;

/** One read-only scan. Addresses are absolute, even when blocks are skipped. */
final class ClassicScan {
    private static final int BLOCK_SIZE = 16;

    static final class TextBlock {
        final int address;
        final String text;

        TextBlock(int address, String text) {
            this.address = address;
            this.text = text;
        }

        String label() {
            return String.format(Locale.ROOT, "块 %02X", address);
        }
    }

    static final class ScanException extends IOException {
        ScanException(String message) {
            super(message);
        }
    }

    interface Authenticate {
        boolean sector(int sector) throws IOException;
    }

    interface ReadBlock {
        byte[] at(int address) throws IOException;
    }

    private ClassicScan() {
    }

    static List<TextBlock> readAll(int sectorCount, IntUnaryOperator blocksInSector,
                                   Authenticate authenticate, ReadBlock readBlock) throws IOException {
        Map<Integer, byte[]> data = new LinkedHashMap<>();
        int first = 0;
        for (int sector = 0; sector < sectorCount; sector++) {
            checkCancelled();
            if (!authenticate.sector(sector)) {
                throw new ScanException("扇区 " + sector + " 认证失败，未发送");
            }
            // Block 0 is manufacturer data. The last block of each sector is its trailer.
            int trailer = first + blocksInSector.applyAsInt(sector) - 1;
            for (int address = Math.max(1, first); address < trailer; address++) {
                checkCancelled();
                byte[] bytes = readBlock.at(address);
                if (bytes == null || bytes.length != BLOCK_SIZE) {
                    throw new ScanException(String.format(Locale.ROOT, "块 %02X 读取不完整，未发送", address));
                }
                data.put(address, bytes);
            }
            first = trailer + 1;
        }

        // Only a complete scan can establish whether a candidate is unique.
        checkCancelled();
        List<TextBlock> candidates = new ArrayList<>();
        boolean hasNonzero = false;
        for (Map.Entry<Integer, byte[]> entry : data.entrySet()) {
            byte[] bytes = entry.getValue();
            int length = bytes.length;
            while (length > 0 && bytes[length - 1] == 0) length--;
            if (length == 0) continue;
            hasNonzero = true;
            if (isPrintableText(bytes, length)) {
                String text = new String(bytes, 0, length, StandardCharsets.US_ASCII);
                candidates.add(new TextBlock(entry.getKey(), text));
            }
        }
        if (candidates.isEmpty()) {
            throw new ScanException(hasNonzero ? "非零块中没有可发送的 ASCII 文本" : "数据块全为零，未发送");
        }
        return candidates;
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    private static boolean isPrintableText(byte[] bytes, int length) {
        boolean hasContent = false;
        for (int i = 0; i < length; i++) {
            if (bytes[i] < 0x20 || bytes[i] > 0x7e) return false;
            if (bytes[i] != ' ') hasContent = true;
        }
        return hasContent;
    }
}
