import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import org.liberationdata.mail.gmail.Headers;
import org.liberationdata.mail.gmail.Mime;

/**
 * Checks that the Java runtime electron/build-service.sh jlinks can read mail in the charsets that live outside
 * java.base, in jdk.charsets, which jdeps can't see, as they are loaded by name (#758). Run by the script on that runtime,
 * with the service's jars, so it is the service's own decoding: a Japanese subject and body in ISO-2022-JP, the usual
 * charset for Japanese mail. Without jdk.charsets the service would show the body's bytes as Latin-1 and the subject's
 * encoded word as it came.
 *
 * Exits 1, naming what failed, when any of them doesn't. Only for the build: not packed in the app.
 */
public final class RuntimeCharsets {
    private RuntimeCharsets() {}

    // Charsets of jdk.charsets that mail is sent in: Japanese, Korean and Chinese ISO-2022, Microsoft's Japanese
    // ISO-2022 and its Hebrew, Arabic and Vietnamese code pages, old Mac mail, Hong Kong's Big5, and an IBM (EBCDIC) one.
    private static final List<String> CHARSETS = List.of(
        "ISO-2022-JP", "ISO-2022-KR", "ISO-2022-CN", "x-windows-iso2022jp", "windows-1255", "windows-1256", "windows-1258",
        "x-MacRoman", "x-Big5-HKSCS-2001", "IBM037");

    public static void main(String[] args) {
        List<String> failed = new ArrayList<>();
        for (String name : CHARSETS) if (!Charset.isSupported(name)) failed.add(name + " is not in the runtime");
        // 日本語 (Japanese) in ISO-2022-JP: ESC $ B, the JIS X 0208 codes, ESC ( B.
        byte[] body = {0x1B, 0x24, 0x42, 0x46, 0x7C, 0x4B, 0x5C, 0x38, 0x6C, 0x1B, 0x28, 0x42};
        String text = Mime.INSTANCE.decodeText(body, "ISO-2022-JP");
        if (!"\u65E5\u672C\u8A9E".equals(text)) failed.add("an ISO-2022-JP body reads as " + escaped(text));
        // こんにちは (hello) as an RFC 2047 encoded word, as a Japanese subject comes.
        String subject = Headers.INSTANCE.decodeWords("=?ISO-2022-JP?B?GyRCJDMkcyRLJEEkTxsoQg==?=");
        if (!"\u3053\u3093\u306B\u3061\u306F".equals(subject)) failed.add("an ISO-2022-JP subject reads as " + escaped(subject));
        if (!failed.isEmpty()) {
            System.err.println("The Java runtime can't read mail in charsets outside java.base (is jdk.charsets in package.json's mailService.jre.runtimeModules?):");
            for (String f : failed) System.err.println("  " + f);
            System.exit(1);
        }
        System.out.println("The Java runtime reads mail in " + String.join(", ", CHARSETS));
    }

    // In ASCII, so it reads the same whatever the console's charset.
    private static String escaped(String s) {
        StringBuilder out = new StringBuilder();
        s.codePoints().forEach(c -> out.append(c >= 0x20 && c < 0x7F ? Character.toString(c) : String.format("\\u%04X", c)));
        return out.toString();
    }
}
