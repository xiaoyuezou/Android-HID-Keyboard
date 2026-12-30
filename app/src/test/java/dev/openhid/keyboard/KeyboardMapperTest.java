package dev.openhid.keyboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import org.junit.Test;
import java.util.List;

public class KeyboardMapperTest {
    @Test
    public void optionalEnterFollowsTheWholeTextWithoutShift() {
        List<KeyboardMapper.KeyStroke> keys = KeyboardMapper.encode("A1Z", true);
        assertEquals(4, keys.size());
        assertEquals(KeyboardMapper.LEFT_SHIFT, keys.get(2).modifier);
        assertEquals(0x1d, keys.get(2).usage);
        assertEquals(0, keys.get(3).modifier);
        assertEquals(0x28, keys.get(3).usage);
    }

    @Test
    public void enterSettingIsCapturedSeparatelyForEachSend() {
        List<KeyboardMapper.KeyStroke> first = KeyboardMapper.encode("7", true);
        List<KeyboardMapper.KeyStroke> next = KeyboardMapper.encode("7", false);
        assertEquals(2, first.size());
        assertEquals(1, next.size());
        assertEquals(1, KeyboardMapper.encode("7").size());
    }

    @Test
    public void enterOptionDoesNotAllowEmptyOrMultilineInput() {
        for (String text : new String[]{null, "", "ab\n", "ab\r", "a\tb", "ab中"}) {
            assertThrows(IllegalArgumentException.class, () -> KeyboardMapper.encode(text, true));
        }
    }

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
            assertEquals("仅支持英文、数字和英文符号；第 3 个字符无法发送", expected.getMessage());
        }
    }
}
