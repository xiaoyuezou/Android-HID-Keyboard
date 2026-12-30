package dev.openhid.keyboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ClassicScanTest {
    private static byte[] block(String text) {
        return Arrays.copyOf(text.getBytes(StandardCharsets.US_ASCII), 16);
    }

    private static List<ClassicScan.TextBlock> scan(ClassicScan.ReadBlock reader) throws IOException {
        return ClassicScan.readAll(16, sector -> 4, sector -> true, reader);
    }

    @Test
    public void readsAll47DataBlocksInOrderEvenAfterFindingText() throws IOException {
        List<Integer> sectors = new ArrayList<>();
        List<Integer> addresses = new ArrayList<>();
        List<ClassicScan.TextBlock> found = ClassicScan.readAll(16, s -> 4, sectors::add, address -> {
            assertEquals(address / 4, (int) sectors.get(sectors.size() - 1));
            addresses.add(address);
            return address == 0x08 ? block("TEST00123") : new byte[16];
        });
        assertEquals(16, sectors.size());
        assertEquals(47, addresses.size());
        int index = 0;
        for (int a = 1; a < 64; a++) {
            if (a % 4 != 3) assertEquals(a, (int) addresses.get(index++));
        }
        assertEquals(1, found.size());
        assertEquals(0x08, found.get(0).address);
        assertEquals("TEST00123", found.get(0).text);
    }

    @Test
    public void findsTextAtAnyDataAddressAndPreservesAsciiZeroes() throws IOException {
        for (int target : new int[]{0x01, 0x06, 0x0A, 0x3E}) {
            List<ClassicScan.TextBlock> found = scan(a -> a == target ? block("000123") : new byte[16]);
            assertEquals(1, found.size());
            assertEquals(target, found.get(0).address);
            assertEquals("000123", found.get(0).text);
        }
    }

    @Test
    public void offersSeparateCandidatesInAddressOrderWithoutSendingBinaryData() throws IOException {
        List<ClassicScan.TextBlock> found = scan(a -> {
            switch (a) {
                case 1: return block("  ");
                case 2: return block("A\0B");
                case 6: return block("ABC 123");
                case 8: return block("A\n");
                case 9: return new byte[]{-1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
                case 10: return block("0123456789ABCDEF");
                default: return new byte[16];
            }
        });
        assertEquals(2, found.size());
        assertEquals("块 06", found.get(0).label());
        assertEquals("ABC 123", found.get(0).text);
        assertEquals("块 0A", found.get(1).label());
        assertEquals("0123456789ABCDEF", found.get(1).text);
    }

    @Test
    public void rejectsEmptyAndBinaryOnlyScans() {
        assertThrows(ClassicScan.ScanException.class, () -> scan(a -> new byte[16]));
        assertThrows(ClassicScan.ScanException.class, () -> scan(a -> block("ABC\r")));
    }

    @Test
    public void neverReturnsAnEarlyCandidateIfTheScanFailsLater() {
        assertThrows(ClassicScan.ScanException.class, () -> ClassicScan.readAll(
                16, sector -> 4, sector -> sector != 15, a -> a == 6 ? block("OK") : new byte[16]));
        assertThrows(IOException.class, () -> scan(a -> {
            if (a == 0x3E) throw new IOException("lost");
            return a == 6 ? block("OK") : new byte[16];
        }));
        assertThrows(ClassicScan.ScanException.class, () -> scan(a ->
                a == 0x3E ? new byte[15] : block("OK")));
    }

    @Test
    public void cancelledScanStopsBeforeTheNextRead() {
        try {
            assertThrows(InterruptedIOException.class, () -> scan(a -> {
                assertEquals(1, a);
                Thread.currentThread().interrupt();
                return block("OK");
            }));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void handlesLargeSectorsOn4kCards() throws IOException {
        List<Integer> addresses = new ArrayList<>();
        List<ClassicScan.TextBlock> found = ClassicScan.readAll(
                40, sector -> sector < 32 ? 4 : 16, sector -> true, a -> {
                    addresses.add(a);
                    return a == 0xFE ? block("FINAL") : new byte[16];
                });
        assertEquals(215, addresses.size());
        assertTrue(addresses.contains(0x83));
        assertEquals(0xFE, found.get(0).address);
    }
}
