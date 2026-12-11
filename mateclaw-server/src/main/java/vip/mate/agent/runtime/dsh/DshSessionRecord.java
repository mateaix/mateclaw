package vip.mate.agent.runtime.dsh;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/** Durable identity only: no prompts or credentials are stored here. */
public final class DshSessionRecord implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;
    private final Path file;
    private final String cwd;
    private final String runtime;
    private final String id;
    private final boolean existing;

    private DshSessionRecord(Path file, FileChannel channel, FileLock lock, String cwd, String runtime, String id, boolean existing) {
        this.file = file; this.channel = channel; this.lock = lock;
        this.cwd = cwd; this.runtime = runtime; this.id = id; this.existing = existing;
    }

    public static DshSessionRecord open(Path home, String conversation, Path cwd, String runtime) throws IOException {
        return open(home, conversation, cwd, runtime, false);
    }

    public static DshSessionRecord open(Path home, String conversation, Path cwd, String runtime, boolean fresh) throws IOException {
        Path directory = home.resolve("mateclaw-session-index");
        if (Files.isSymbolicLink(directory)) throw new IOException("DSH_SESSION_INDEX_UNSAFE");
        Files.createDirectories(directory);
        String key = UUID.nameUUIDFromBytes(conversation.getBytes(StandardCharsets.UTF_8)).toString();
        Path file = directory.resolve(key + ".json");
        Path lockFile = directory.resolve(key + ".lock");
        if (Files.isSymbolicLink(file) || Files.isSymbolicLink(lockFile)) throw new IOException("DSH_SESSION_INDEX_UNSAFE");
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = null;
        try {
            lock = channel.tryLock();
            if (lock == null) throw new IOException("DSH_SESSION_BUSY");
            String resolvedCwd = cwd.toRealPath().toString();
            if (fresh) Files.deleteIfExists(file);
            boolean existing = Files.exists(file);
            String id = UUID.randomUUID().toString();
            if (existing) {
                if (Files.size(file) > 8192) throw new IOException("DSH_SESSION_RECORD_TOO_LARGE");
                var record = new ObjectMapper().readTree(Files.readString(file));
                if (!resolvedCwd.equals(record.path("cwd").asText()) || !runtime.equals(record.path("runtime").asText()))
                    throw new IOException("DSH_SESSION_SCOPE_CHANGED: select fresh session mode to start a new session");
                id = record.path("id").asText();
                try { UUID.fromString(id); } catch (IllegalArgumentException error) { throw new IOException("DSH_SESSION_RECORD_INVALID", error); }
            }
            return new DshSessionRecord(file, channel, lock, resolvedCwd, runtime, id, existing);
        } catch (Exception error) {
            if (lock != null) lock.release();
            channel.close();
            throw new IOException("DSH_SESSION_OPEN_FAILED: " + error.getMessage(), error);
        }
    }

    public String id() { return id; }
    public boolean existing() { return existing; }

    public void persist() throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "session-", ".tmp");
        try {
            Files.writeString(temporary, new ObjectMapper().writeValueAsString(Map.of("id", id, "cwd", cwd, "runtime", runtime)));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    @Override public synchronized void close() throws IOException {
        try { if (lock.isValid()) lock.release(); } finally { if (channel.isOpen()) channel.close(); }
    }
}
