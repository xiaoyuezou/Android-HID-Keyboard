package dev.openhid.keyboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.List;

public class TagMappingTsvTest {
    @Test
    public void preservesLeadingZeroesAndNormalizesUid() throws Exception {
        List<TagMappingTsv.Entry> rows = TagMappingTsv.read(
                new StringReader("uid\tvalue\nA1:B2:C3:D4\t00000123\n"));
        assertEquals(1, rows.size());
        assertEquals("A1B2C3D4", rows.get(0).uid);
        assertEquals("00000123", rows.get(0).value);

        StringWriter output = new StringWriter();
        TagMappingTsv.write(output, rows);
        assertEquals("uid\tvalue\nA1B2C3D4\t00000123\n", output.toString());
    }

    @Test
    public void rejectsDuplicateUid() throws Exception {
        try {
            TagMappingTsv.read(new StringReader("uid\tvalue\nA1B2C3D4\t1\na1:b2:c3:d4\t2\n"));
            fail("Expected duplicate UID");
        } catch (IllegalArgumentException expected) {
            assertEquals("第 3 行：UID 重复", expected.getMessage());
        }
    }

    @Test
    public void rejectsUnicodeValuesBeforeImport() throws Exception {
        try {
            TagMappingTsv.read(new StringReader("uid\tvalue\nA1B2C3D4\t中文\n"));
            fail("Expected unsupported output text");
        } catch (IllegalArgumentException expected) {
            assertEquals("第 2 行：仅支持英文、数字和英文符号；第 1 个字符无法发送",
                    expected.getMessage());
        }
    }

    @Test
    public void permitsPrintableSymbolsInOutput() throws Exception {
        StringWriter output = new StringWriter();
        TagMappingTsv.write(output, Arrays.asList(
                new TagMappingTsv.Entry("A1B2C3D4", "A, B\"C")));
        assertEquals("uid\tvalue\nA1B2C3D4\tA, B\"C\n", output.toString());
    }
}
