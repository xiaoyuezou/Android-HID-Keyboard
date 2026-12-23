package dev.openhid.keyboard;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** A small, text based backup format for UID to keyboard text mappings. */
public final class TagMappingTsv {
    private static final int MAX_ROWS = 50000;

    private TagMappingTsv() { }

    public static String normalizeUid(String uid) {
        if (uid == null) throw new IllegalArgumentException("标签 UID 不能为空");
        String normalized = uid.trim().replace(":", "").replace("-", "")
                .replace(" ", "").toUpperCase(Locale.ROOT);
        if (normalized.length() < 2 || normalized.length() > 64 || normalized.length() % 2 != 0) {
            throw new IllegalArgumentException("标签 UID 必须是完整的十六进制字节");
        }
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) {
                throw new IllegalArgumentException("标签 UID 含非十六进制字符");
            }
        }
        return normalized;
    }

    public static void validateValue(String value) {
        if (value == null || value.length() > 256) {
            throw new IllegalArgumentException("输出值最多 256 个字符");
        }
        KeyboardMapper.encode(value);
    }

    public static List<Entry> read(Reader source) throws IOException {
        BufferedReader input = source instanceof BufferedReader
                ? (BufferedReader) source : new BufferedReader(source);
        String header = input.readLine();
        if (header != null && header.startsWith("\uFEFF")) header = header.substring(1);
        if (!"uid\tvalue".equalsIgnoreCase(header)) {
            throw new IllegalArgumentException("文件第一行必须是 uid 和 value 两列，以 Tab 分隔");
        }
        List<Entry> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String line;
        int lineNumber = 1;
        while ((line = input.readLine()) != null) {
            lineNumber++;
            if (line.isEmpty()) continue;
            int separator = line.indexOf('\t');
            if (separator < 0 || line.indexOf('\t', separator + 1) >= 0) {
                throw new IllegalArgumentException("第 " + lineNumber + " 行不是两列");
            }
            try {
                String uid = normalizeUid(line.substring(0, separator));
                String value = line.substring(separator + 1);
                validateValue(value);
                if (!seen.add(uid)) throw new IllegalArgumentException("UID 重复");
                result.add(new Entry(uid, value));
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("第 " + lineNumber + " 行：" + error.getMessage(), error);
            }
            if (result.size() > MAX_ROWS) {
                throw new IllegalArgumentException("映射文件超过 " + MAX_ROWS + " 行");
            }
        }
        return result;
    }

    public static void write(Writer output, List<Entry> entries) throws IOException {
        output.write("uid\tvalue\n");
        for (Entry entry : entries) {
            output.write(normalizeUid(entry.uid));
            output.write('\t');
            validateValue(entry.value);
            output.write(entry.value);
            output.write('\n');
        }
        output.flush();
    }

    public static final class Entry {
        public final String uid;
        public final String value;

        public Entry(String uid, String value) {
            this.uid = uid;
            this.value = value;
        }
    }
}
