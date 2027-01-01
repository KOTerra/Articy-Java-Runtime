package com.articy.runtime.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Abstraction over an Articy export package source (filesystem directory, {@code .articygen} ZIP
 * archive, or in-memory ZIP {@link InputStream}).
 *
 * <p>All entry paths use forward slashes ({@code /}) with no leading slash. Windows backslash
 * separators ({@code \}) found in exports created on Windows are normalized automatically. Path
 * traversal segments ({@code ..}) are rejected.
 */
public interface ArticyResourceProvider extends AutoCloseable {

    /**
     * Opens a stream for reading the resource at {@code relativePath}.
     *
     * @throws IOException if the resource does not exist, escapes the root, or cannot be read.
     */
    InputStream open(String relativePath) throws IOException;

    /**
     * Returns {@code true} if a resource exists at {@code relativePath}.
     */
    boolean exists(String relativePath);

    /**
     * Lists all available entry paths in deterministic sorted order, using normalized {@code /}
     * separators with no leading {@code /}.
     */
    List<String> listEntries();

    @Override
    default void close() throws IOException {
        // No-op by default.
    }

    /**
     * Creates a provider backed by an exploded export directory on the filesystem.
     */
    static ArticyResourceProvider forDirectory(final File dir) {
        if (dir == null) {
            throw new IllegalArgumentException("dir must not be null");
        }
        return new DirectoryResourceProvider(dir);
    }

    /**
     * Creates a provider backed by a ZIP / {@code .articygen} archive file. Entry names containing
     * Windows {@code \} separators are normalized to {@code /}.
     */
    static ArticyResourceProvider forArchive(final File zipFile) throws IOException {
        if (zipFile == null) {
            throw new IllegalArgumentException("zipFile must not be null");
        }
        return new ZipFileResourceProvider(zipFile);
    }

    /**
     * Reads all entries from a ZIP {@link InputStream} into memory so platforms without direct
     * {@link File} access (Android APK assets, desktop fat JARs, iOS RoboVM bundles) can load
     * archives directly from streams.
     */
    static ArticyResourceProvider forZipStream(final InputStream zipStream) throws IOException {
        if (zipStream == null) {
            throw new IllegalArgumentException("zipStream must not be null");
        }
        return new InMemoryZipResourceProvider(zipStream);
    }

    /**
     * Normalizes a relative resource path: converts {@code \} to {@code /}, strips leading
     * slashes, collapses empty/{@code .} segments, and rejects {@code ..} traversal segments.
     */
    static String normalizePath(String relativePath) {
        if (relativePath == null) {
            throw new IllegalArgumentException("relativePath must not be null");
        }
        String unified = relativePath.replace('\\', '/');
        String[] rawSegments = unified.split("/");
        StringBuilder sb = new StringBuilder();
        for (String seg : rawSegments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new IllegalArgumentException("Path traversal is not allowed: " + relativePath);
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(seg);
        }
        return sb.toString();
    }

    final class DirectoryResourceProvider implements ArticyResourceProvider {
        private final File baseDir;
        private final String canonicalBase;

        DirectoryResourceProvider(File dir) {
            this.baseDir = dir;
            String base;
            try {
                base = dir.getCanonicalPath();
            } catch (IOException e) {
                base = dir.getAbsolutePath();
            }
            this.canonicalBase = base.endsWith(File.separator) ? base : base + File.separator;
        }

        private File resolve(String relativePath) throws IOException {
            String normalized = normalizePath(relativePath);
            if (normalized.isEmpty()) {
                throw new FileNotFoundException("Empty resource path");
            }
            File target = new File(baseDir, normalized.replace('/', File.separatorChar));
            String targetCanonical = target.getCanonicalPath();
            if (!targetCanonical.startsWith(canonicalBase)) {
                throw new IOException("Resource path escapes export directory: " + relativePath);
            }
            return target;
        }

        @Override
        public InputStream open(String relativePath) throws IOException {
            File target = resolve(relativePath);
            if (!target.isFile()) {
                throw new FileNotFoundException("Resource not found: " + relativePath);
            }
            return new FileInputStream(target);
        }

        @Override
        public boolean exists(String relativePath) {
            if (relativePath == null) {
                return false;
            }
            try {
                return resolve(relativePath).isFile();
            } catch (IllegalArgumentException | IOException e) {
                return false;
            }
        }

        @Override
        public List<String> listEntries() {
            List<String> entries = new ArrayList<String>();
            if (baseDir.isDirectory()) {
                collectFiles(baseDir, "", entries);
            }
            Collections.sort(entries);
            return Collections.unmodifiableList(entries);
        }

        private void collectFiles(File dir, String prefix, List<String> out) {
            File[] children = dir.listFiles();
            if (children == null) {
                return;
            }
            for (File child : children) {
                String rel = prefix.isEmpty() ? child.getName() : prefix + "/" + child.getName();
                if (child.isDirectory()) {
                    collectFiles(child, rel, out);
                } else if (child.isFile()) {
                    out.add(rel);
                }
            }
        }
    }

    final class ZipFileResourceProvider implements ArticyResourceProvider {
        private final ZipFile zip;
        private final Map<String, ZipEntry> entries = new LinkedHashMap<String, ZipEntry>();
        private final List<String> sortedNames;

        ZipFileResourceProvider(File zipFile) throws IOException {
            this.zip = new ZipFile(zipFile);
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                try {
                    String normalized = normalizePath(entry.getName());
                    if (!normalized.isEmpty()) {
                        entries.put(normalized, entry);
                    }
                } catch (IllegalArgumentException ignored) {
                    // Ignore unsafe entry names carrying traversal segments.
                }
            }
            List<String> names = new ArrayList<String>(entries.keySet());
            Collections.sort(names);
            this.sortedNames = Collections.unmodifiableList(names);
        }

        @Override
        public InputStream open(String relativePath) throws IOException {
            String normalized;
            try {
                normalized = normalizePath(relativePath);
            } catch (IllegalArgumentException e) {
                throw new IOException(e.getMessage(), e);
            }
            ZipEntry entry = entries.get(normalized);
            if (entry == null) {
                throw new FileNotFoundException("Resource not found in archive: " + relativePath);
            }
            return zip.getInputStream(entry);
        }

        @Override
        public boolean exists(String relativePath) {
            if (relativePath == null) {
                return false;
            }
            try {
                return entries.containsKey(normalizePath(relativePath));
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        @Override
        public List<String> listEntries() {
            return sortedNames;
        }

        @Override
        public void close() throws IOException {
            zip.close();
        }
    }

    final class InMemoryZipResourceProvider implements ArticyResourceProvider {
        private final Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        private final List<String> sortedNames;

        InMemoryZipResourceProvider(InputStream zipStream) throws IOException {
            byte[] buffer = new byte[8192];
            try (ZipInputStream zis = new ZipInputStream(zipStream)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) {
                        zis.closeEntry();
                        continue;
                    }
                    String normalized;
                    try {
                        normalized = normalizePath(entry.getName());
                    } catch (IllegalArgumentException ignored) {
                        zis.closeEntry();
                        continue;
                    }
                    if (!normalized.isEmpty()) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        int read;
                        while ((read = zis.read(buffer)) != -1) {
                            baos.write(buffer, 0, read);
                        }
                        entries.put(normalized, baos.toByteArray());
                    }
                    zis.closeEntry();
                }
            }
            List<String> names = new ArrayList<String>(entries.keySet());
            Collections.sort(names);
            this.sortedNames = Collections.unmodifiableList(names);
        }

        @Override
        public InputStream open(String relativePath) throws IOException {
            String normalized;
            try {
                normalized = normalizePath(relativePath);
            } catch (IllegalArgumentException e) {
                throw new IOException(e.getMessage(), e);
            }
            byte[] data = entries.get(normalized);
            if (data == null) {
                throw new FileNotFoundException("Resource not found in ZIP stream: " + relativePath);
            }
            return new ByteArrayInputStream(data);
        }

        @Override
        public boolean exists(String relativePath) {
            if (relativePath == null) {
                return false;
            }
            try {
                return entries.containsKey(normalizePath(relativePath));
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        @Override
        public List<String> listEntries() {
            return sortedNames;
        }
    }
}
