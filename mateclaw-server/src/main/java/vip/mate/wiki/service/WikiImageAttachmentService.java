package vip.mate.wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import vip.mate.wiki.WikiProperties;
import vip.mate.wiki.model.WikiRawMaterialEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;

/** Content-addressed PDF images, isolated by the owning knowledge base and raw material. */
@Service
@RequiredArgsConstructor
public class WikiImageAttachmentService {
    private final WikiProperties properties;
    private final PdfImageExtractor extractor;
    private final ObjectMapper json;
    private final ReentrantLock[] locks = IntStream.range(0, 64)
            .mapToObj(index -> new ReentrantLock()).toArray(ReentrantLock[]::new);

    public record Attachment(int page, int index, String filename) {}
    public record Manifest(int version, String source, List<Attachment> images) {}

    public String enrich(WikiRawMaterialEntity raw, String text) throws IOException {
        if (!"pdf".equals(raw.getSourceType()) || raw.getSourcePath() == null) return text;
        var lock = lock(raw.getId());
        lock.lock();
        try {
            Path source = Path.of(raw.getSourcePath());
            String stamp = source.toAbsolutePath() + ":" + Files.size(source) + ":" + Files.getLastModifiedTime(source);
            Path directory = directory(raw.getKbId(), raw.getId(), true);
            Path manifestPath = directory.resolve("manifest.json");
            Manifest manifest = null;
            if (Files.isSymbolicLink(manifestPath)) throw new IOException("Unsafe image manifest");
            if (Files.isRegularFile(manifestPath)) {
                try { manifest = json.readValue(Files.readAllBytes(manifestPath), Manifest.class); }
                catch (IOException invalid) { manifest = null; }
            }
            boolean missingImage = manifest != null && manifest.images() != null && manifest.images().stream()
                    .anyMatch(image -> !validFilename(image.filename())
                            || !Files.isRegularFile(directory.resolve(image.filename()), LinkOption.NOFOLLOW_LINKS));
            if (manifest == null || manifest.images() == null || manifest.version() != 1
                    || !stamp.equals(manifest.source()) || missingImage) {
                List<Attachment> images = new ArrayList<>();
                for (PdfImageExtractor.EmbeddedImage image : extractor.extractImages(source)) {
                    String filename = hash(image.png()) + ".png";
                    Path target = directory.resolve(filename);
                    if (Files.isSymbolicLink(target)) throw new IOException("Unsafe image attachment");
                    if (!Files.isRegularFile(target)) writeAtomic(target, image.png());
                    images.add(new Attachment(image.page(), image.index(), filename));
                }
                manifest = new Manifest(1, stamp, List.copyOf(images));
                writeAtomic(manifestPath, json.writeValueAsBytes(manifest));
            }
            StringBuilder output = new StringBuilder(text == null ? "" : text);
            boolean heading = false;
            for (Attachment image : manifest.images()) {
                if (!validFilename(image.filename())) continue;
                String url = prefix(raw.getKbId(), raw.getId()) + image.filename();
                if (output.indexOf(url) >= 0) continue;
                if (!heading) { output.append("\n\n## PDF 图片\n"); heading = true; }
                output.append("\n![PDF 第 ").append(image.page()).append(" 页图片 ")
                        .append(image.index()).append("](").append(url).append(")\n");
            }
            return output.toString();
        } finally { lock.unlock(); }
    }

    public byte[] read(Long kbId, Long rawId, String filename) throws IOException {
        if (!validFilename(filename)) throw new NoSuchFileException("Invalid image name");
        Path file = directory(kbId, rawId, false).resolve(filename);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 5_000_000)
            throw new NoSuchFileException("Image not found");
        return Files.readAllBytes(file);
    }

    public void delete(Long kbId, Long rawId) throws IOException {
        var lock = lock(rawId);
        lock.lock();
        try {
            Path directory;
            try { directory = directory(kbId, rawId, false); }
            catch (NoSuchFileException absent) { return; }
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        } finally { lock.unlock(); }
    }

    public static String prefix(Long kbId, Long rawId) {
        return "/api/v1/wiki/knowledge-bases/" + kbId + "/raw/" + rawId + "/images/";
    }

    private ReentrantLock lock(Long rawId) {
        if (rawId == null || rawId <= 0) throw new IllegalArgumentException("Raw ID required");
        return locks[(int) (rawId & 63)];
    }

    private Path directory(Long kbId, Long rawId, boolean create) throws IOException {
        if (kbId == null || rawId == null || kbId <= 0 || rawId <= 0)
            throw new IOException("Invalid attachment scope");
        Path upload = Path.of(properties.getUploadDir()).toAbsolutePath().normalize();
        if (create) Files.createDirectories(upload);
        Path root = upload.toRealPath();
        Path current = root;
        for (String component : List.of(".wiki-images", kbId.toString(), rawId.toString())) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) throw new IOException("Symlinked attachment directory");
            if (create) Files.createDirectories(current);
            if (!current.toRealPath().startsWith(root)) throw new IOException("Attachment escaped upload root");
        }
        return current;
    }

    private static boolean validFilename(String filename) {
        return filename != null && filename.matches("[a-f0-9]{64}\\.png");
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".image-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
}
