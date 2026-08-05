package com.articy.runtime.json;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads JSON documents into {@link JsonNode} trees.
 *
 * <p>Stands in for the Jackson {@code ObjectMapper} the runtime used to depend on, exposing only
 * the {@code readTree} overloads the loader needs. Instances are immutable and therefore safe to
 * share across threads, matching the previous contract.
 */
public final class JsonMapper {

    /** Reads the whole stream, decodes it as UTF-8 and parses it. The stream is not closed. */
    public JsonNode readTree(InputStream stream) throws IOException {
        if (stream == null) {
            throw new JsonException("No JSON input stream");
        }
        return readTree(readUtf8(stream));
    }

    public JsonNode readTree(File file) throws IOException {
        if (file == null) {
            throw new JsonException("No JSON input file");
        }
        InputStream stream = new FileInputStream(file);
        try {
            return readTree(readUtf8(stream));
        } catch (JsonException e) {
            // Re-wrap so a malformed export names the offending file, not just a line number.
            throw new JsonException(file.getName() + ": " + e.getMessage(), e);
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Nothing useful to do while unwinding; the parse result or error is what matters.
            }
        }
    }

    public JsonNode readTree(String text) throws IOException {
        return JsonReader.parse(text);
    }

    private static String readUtf8(InputStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, stream.available()));
        byte[] buffer = new byte[8192];
        int read;
        while ((read = stream.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), "UTF-8");
    }
}
