package forge.game.telemetry;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;
import java.util.zip.*;

/** Access to finalized journals; preferences are separate from the journals. */
public final class TelemetryStorage {
    private final Path userDir;
    private static final String ENABLED = ".fork-telemetry-enabled";
    public TelemetryStorage(File userDir) { this.userDir = userDir.toPath().toAbsolutePath().normalize(); }
    public Path directory() { return userDir.resolve("telemetry"); }
    public boolean enabled() { return Files.isRegularFile(userDir.resolve(ENABLED), LinkOption.NOFOLLOW_LINKS); }
    public void setEnabled(boolean enabled) throws IOException {
        Path marker = userDir.resolve(ENABLED);
        if (enabled) {
            Files.createDirectories(userDir);
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createFile(marker); } catch (FileAlreadyExistsException ignored) { }
            }
            if (!enabled()) throw new IOException("Invalid telemetry preference file");
        } else {
            Files.deleteIfExists(marker);
        }
    }
    public static boolean isJournalName(String name) {
        return name != null && name.matches("game-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.json");
    }
    public static final class Entry {
        public final String name;
        public final long size;
        public final Instant modified;
        Entry(String name, BasicFileAttributes attrs) {
            this.name = name; size = attrs.size(); modified = attrs.lastModifiedTime().toInstant();
        }
        @Override public String toString() {
            return modified.toString().replace('T', ' ').replace("Z", " UTC") + "  |  " + name.substring(5, 13) + "  |  " + (size / 1024) + " KiB";
        }
    }
    public List<Entry> list() throws IOException {
        Path dir = directory();
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return Collections.emptyList();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid telemetry directory");
        List<Entry> result = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                String name = p.getFileName().toString();
                if (!isJournalName(name)) continue;
                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (a.isRegularFile()) result.add(new Entry(name, a));
            }
        }
        result.sort(Comparator.comparing((Entry e) -> e.modified).reversed().thenComparing(e -> e.name));
        return result;
    }
    public InputStream open(String name) throws IOException {
        if (!isJournalName(name) || !Files.isDirectory(directory(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid recording name or directory");
        Path path = directory().resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Recording not found: " + name);
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
    }
    /** Delete only explicitly selected, finalized journal filenames. Never recurse. */
    public DeletionResult deleteRecordings(Collection<String> names) throws IOException {
        Set<String> snapshot = new LinkedHashSet<>(names);
        for (String name : snapshot) {
            if (!isJournalName(name)) throw new IOException("Invalid recording name: " + name);
        }
        Path dir = directory();
        if (!snapshot.isEmpty() && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid telemetry directory");
        }
        int deleted = 0;
        List<String> failures = new ArrayList<>();
        for (String name : snapshot) {
            Path path = dir.resolve(name);
            try {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Not a regular recording or no longer available");
                }
                Files.delete(path);
                deleted++;
            } catch (IOException | SecurityException ex) {
                failures.add(name + ": " + ex.getMessage());
            }
        }
        return new DeletionResult(deleted, failures);
    }
    public static final class DeletionResult {
        public final int deleted;
        public final List<String> failures;
        DeletionResult(int deleted, List<String> failures) {
            this.deleted = deleted;
            this.failures = Collections.unmodifiableList(new ArrayList<>(failures));
        }
        public String summary() {
            return "Deleted " + deleted + " recording(s)." + (failures.isEmpty() ? "" :
                    "\nNot deleted: " + failures.size() + "\n" + String.join("\n", failures));
        }
    }
    public static String historySummary(List<Entry> entries) {
        long bytes = 0;
        for (Entry entry : entries) bytes += entry.size;
        return String.format(Locale.ROOT, "%d recording(s) — %.2f MiB", entries.size(), bytes / 1048576.0);
    }
    public static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
    }
    /** Does not close caller's stream. */
    public void exportOne(String name, OutputStream out) throws IOException {
        try (InputStream in = open(name)) { copy(in, out); }
    }
    /** Snapshot names at invocation; preserves even truncated journals byte-for-byte. */
    public int exportAll(OutputStream out) throws IOException {
        List<Entry> snapshot = list();
        if (snapshot.isEmpty()) throw new IOException("No recordings to export");
        // Closing ZipOutputStream releases deflater resources without closing caller's stream.
        try (ZipOutputStream zip = new ZipOutputStream(new FilterOutputStream(out) {
            @Override public void close() throws IOException { flush(); }
            @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }
        })) {
            for (Entry e : snapshot) {
                ZipEntry member = new ZipEntry(e.name);
                member.setTime(e.modified.toEpochMilli());
                zip.putNextEntry(member);
                exportOne(e.name, zip);
                zip.closeEntry();
            }
        }
        return snapshot.size();
    }
    public static String zipName() { return "forge-telemetry-" + UUID.randomUUID() + ".zip"; }
    public static boolean isExportName(String name) {
        return isJournalName(name) || (name != null && name.matches("forge-telemetry-[0-9a-fA-F-]{36}\\.zip"));
    }
}
