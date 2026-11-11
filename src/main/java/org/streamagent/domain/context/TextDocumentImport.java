package org.streamagent.domain.context;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

/** A bounded text importer. Content is data: Markdown is neither executed nor resolved remotely. */
public final class TextDocumentImport {
    public static final int MAX_BYTES = KnowledgeService.MAX_DOCUMENT_CHARACTERS * 4 + 3;
    private static final int MAX_BASE64_CHARACTERS = ((MAX_BYTES + 2) / 3) * 4;

    private TextDocumentImport() {}

    public static String format(String format) {
        if (format == null || !Set.of("text/plain", "text/markdown").contains(format))
            throw new IllegalArgumentException("unsupported document format");
        return format;
    }

    public static String decode(String format, String base64) {
        format(format);
        if (base64 == null || base64.isBlank() || base64.length() > MAX_BASE64_CHARACTERS)
            throw new IllegalArgumentException("invalid document bytes");
        final byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("invalid document encoding");
        }
        if (bytes.length > MAX_BYTES)
            throw new IllegalArgumentException("document byte limit exceeded");
        try {
            String content =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString();
            if (content.startsWith("\uFEFF")) content = content.substring(1);
            if (content.isBlank()
                    || content.indexOf('\0') >= 0
                    || TextTerms.characters(content) > KnowledgeService.MAX_DOCUMENT_CHARACTERS)
                throw new IllegalArgumentException("invalid document text");
            return content;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("document must be valid UTF-8");
        }
    }
}
