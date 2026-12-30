package dev.openhid.keyboard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Maps printable US-layout ASCII characters to HID keyboard usages. */
public final class KeyboardMapper {
    public static final int LEFT_SHIFT = 0x02;
    static final int ENTER = 0x28;

    private KeyboardMapper() {
    }

    public static List<KeyStroke> encode(String text) {
        return encode(text, false);
    }

    public static List<KeyStroke> encode(String text, boolean appendEnter) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("输入内容不能为空");
        }
        List<KeyStroke> result = new ArrayList<>(text.length() + (appendEnter ? 1 : 0));
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new IllegalArgumentException("仅支持英文、数字和英文符号；第 " + (i + 1) + " 个字符无法发送");
            }
            result.add(map(c));
        }
        // Only the explicit option can generate Enter. Input remains printable ASCII.
        if (appendEnter) result.add(plain(ENTER));
        return Collections.unmodifiableList(result);
    }

    private static KeyStroke map(char c) {
        if (c >= 'a' && c <= 'z') {
            return new KeyStroke(0, 0x04 + c - 'a');
        }
        if (c >= 'A' && c <= 'Z') {
            return new KeyStroke(LEFT_SHIFT, 0x04 + c - 'A');
        }
        if (c >= '1' && c <= '9') {
            return new KeyStroke(0, 0x1e + c - '1');
        }
        switch (c) {
            case '0': return new KeyStroke(0, 0x27);
            case '!': return shifted(0x1e);
            case '@': return shifted(0x1f);
            case '#': return shifted(0x20);
            case '$': return shifted(0x21);
            case '%': return shifted(0x22);
            case '^': return shifted(0x23);
            case '&': return shifted(0x24);
            case '*': return shifted(0x25);
            case '(': return shifted(0x26);
            case ')': return shifted(0x27);
            case ' ': return plain(0x2c);
            case '-': return plain(0x2d);
            case '_': return shifted(0x2d);
            case '=': return plain(0x2e);
            case '+': return shifted(0x2e);
            case '[': return plain(0x2f);
            case '{': return shifted(0x2f);
            case ']': return plain(0x30);
            case '}': return shifted(0x30);
            case '\\': return plain(0x31);
            case '|': return shifted(0x31);
            case ';': return plain(0x33);
            case ':': return shifted(0x33);
            case '\'': return plain(0x34);
            case '"': return shifted(0x34);
            case '`': return plain(0x35);
            case '~': return shifted(0x35);
            case ',': return plain(0x36);
            case '<': return shifted(0x36);
            case '.': return plain(0x37);
            case '>': return shifted(0x37);
            case '/': return plain(0x38);
            case '?': return shifted(0x38);
            default: throw new IllegalArgumentException("不支持的字符: " + c);
        }
    }

    private static KeyStroke plain(int usage) {
        return new KeyStroke(0, usage);
    }

    private static KeyStroke shifted(int usage) {
        return new KeyStroke(LEFT_SHIFT, usage);
    }

    public static final class KeyStroke {
        public final int modifier;
        public final int usage;

        KeyStroke(int modifier, int usage) {
            this.modifier = modifier;
            this.usage = usage;
        }
    }
}
