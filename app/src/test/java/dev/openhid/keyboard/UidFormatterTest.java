package dev.openhid.keyboard;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class UidFormatterTest {
    @Test
    public void preservesLeadingZeroesAndUnsignedBytes() {
        byte[] uid = {0x00, 0x12, (byte) 0xFE};
        assertEquals("0012FE", UidFormatter.format(uid, false));
        assertEquals("FE1200", UidFormatter.format(uid, true));
    }
}
