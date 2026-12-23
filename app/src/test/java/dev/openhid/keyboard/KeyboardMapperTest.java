package dev.openhid.keyboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;
import java.util.List;

public class KeyboardMapperTest {
    @Test
    public void uidCharactersUseExpectedKeys() {
        List<KeyboardMapper.KeyStroke> keys = KeyboardMapper.encode("0Af9");
        assertEquals(0x27, keys.get(0).usage);
        assertEquals(0, keys.get(0).modifier);
        assertEquals(0x04, keys.get(1).usage);
        assertEquals(KeyboardMapper.LEFT_SHIFT, keys.get(1).modifier);
        assertEquals(0x09, keys.get(2).usage);
        assertEquals(0x26, keys.get(3).usage);
    }

    @Test
    public void punctuationUsesShiftWhereNeeded() {
        List<KeyboardMapper.KeyStroke> keys = KeyboardMapper.encode("a_?");
        assertEquals(0, keys.get(0).modifier);
        assertEquals(KeyboardMapper.LEFT_SHIFT, keys.get(1).modifier);
        assertEquals(0x2d, keys.get(1).usage);
        assertEquals(KeyboardMapper.LEFT_SHIFT, keys.get(2).modifier);
        assertEquals(0x38, keys.get(2).usage);
    }

    @Test
    public void unsupportedUnicodeIsRejectedBeforeAnySending() {
        try {
            KeyboardMapper.encode("AB中");
            fail("Expected unsupported character");
        } catch (IllegalArgumentException expected) {
            assertEquals("仅支持单行 ASCII 文本；第 3 个字符不支持", expected.getMessage());
        }
    }
}
