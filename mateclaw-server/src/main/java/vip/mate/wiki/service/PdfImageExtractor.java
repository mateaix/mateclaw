package vip.mate.wiki.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import vip.mate.tool.image.vision.ImageVisionService;
import vip.mate.tool.image.vision.VisionRequest;
import vip.mate.tool.image.vision.VisionResult;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Collections;
import java.util.IdentityHashMap;

/**
 * Extracts inline images from a PDF and runs each through the vision-in
 * pipeline to produce a {@code [图 P{page}#{idx}]: <caption>} marker line.
 *
 * <p>Constants follow standard image-extractor conventions:
 * <ul>
 *   <li>Min image side: 100 px (filters favicon-sized logos and dividers)</li>
 *   <li>Max images per PDF: 50 (vision API cost guard; tunable in a follow-up
 *       once production cost data is in)</li>
 * </ul>
 *
 * <p>Output is appended to the compile pipeline's main text body so chunks
 * become searchable by their image content (e.g. searching "营收" finds
 * pages with revenue charts even if the figure caption is below the chart).
 *
 * @author MateClaw Team
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PdfImageExtractor {

    public record EmbeddedImage(int page, int index, byte[] png) {}

    /** Extract bounded raster assets independently of the optional vision pipeline. */
    public List<EmbeddedImage> extractImages(Path pdfPath) throws IOException {
        List<EmbeddedImage> images = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(pdfPath.toFile())) {
            int page = 0;
            for (PDPage entry : doc.getPages()) {
                Set<COSDictionary> visited = Collections.newSetFromMap(new IdentityHashMap<>());
                collectImages(entry.getResources(), ++page, images, visited, 0);
                if (images.size() >= MAX_IMAGES_PER_PDF) break;
            }
        }
        return List.copyOf(images);
    }

    private void collectImages(PDResources resources, int page, List<EmbeddedImage> images,
                               Set<COSDictionary> visited, int depth) throws IOException {
        if (resources == null || depth > 16 || !visited.add(resources.getCOSObject())) return;
        for (COSName name : resources.getXObjectNames()) {
            if (images.size() >= MAX_IMAGES_PER_PDF) return;
            try {
                PDXObject object = resources.getXObject(name);
                if (object instanceof PDFormXObject form) {
                    collectImages(form.getResources(), page, images, visited, depth + 1);
                } else if (object instanceof PDImageXObject image) {
                    if (image.getWidth() < MIN_IMAGE_SIDE_PX || image.getHeight() < MIN_IMAGE_SIDE_PX) continue;
                    if ((long) image.getWidth() * image.getHeight() > 20_000_000L) {
                        log.warn("[PdfImage] Skipping oversized raster page={} name={}", page, name);
                        continue;
                    }
                    byte[] png = encodeAsPng(image.getImage());
                    long bytes = images.stream().mapToLong(item -> item.png().length).sum();
                    if (png.length > 5_000_000 || bytes + png.length > 20_000_000) {
                        log.warn("[PdfImage] Image byte budget exceeded page={} name={}", page, name);
                        continue;
                    }
                    int index = (int) images.stream().filter(item -> item.page() == page).count() + 1;
                    images.add(new EmbeddedImage(page, index, png));
                }
            } catch (IOException | RuntimeException error) {
                log.warn("[PdfImage] Image extraction failed page={} name={}: {}", page, name, error.getMessage());
            }
        }
    }

    private static final int MIN_IMAGE_SIDE_PX = 100;
    private static final int MAX_IMAGES_PER_PDF = 50;

    private final ImageVisionService imageVisionService;

    /**
     * Optional dependency: when {@link #captionInlineImages(Path)} is called
     * but no vision service is wired (test harness, vision module excluded),
     * the extractor returns an empty list rather than NPE-ing.
     */
    @Autowired(required = false)
    private void noopWhenVisionAbsent() {
        // Marker method; the @RequiredArgsConstructor field is required at
        // runtime in production. Tests construct the extractor directly with
        // a mock or a no-op wrapper.
    }

    /**
     * Walks every page of {@code pdfPath}, captions each qualifying inline
     * image, and returns the rendered marker lines in document order.
     *
     * <p>Returns an empty list when the PDF can't be opened, contains no
     * inline images, or all images fall below the size threshold. Per-image
     * vision failures are logged and skipped; the rest of the document is
     * still processed.
     */
    public List<String> captionInlineImages(Path pdfPath) {
        if (pdfPath == null) {
            return List.of();
        }
        File pdfFile = pdfPath.toFile();
        if (!pdfFile.isFile()) {
            log.warn("[PdfImage] PDF path is not a regular file: {}", pdfPath);
            return List.of();
        }

        List<String> snippets = new ArrayList<>();
        try {
            for (EmbeddedImage image : extractImages(pdfPath)) {
                String caption = captionOrNull(image.png());
                if (caption != null && !caption.isBlank())
                    snippets.add(String.format("[图 P%d#%d]: %s", image.page(), image.index(), caption));
            }
        } catch (IOException error) {
            log.warn("[PdfImage] PDF load failed for {}: {}", pdfPath, error.getMessage());
        }

        log.info("[PdfImage] captioned {} image(s) from {}", snippets.size(), pdfPath);
        return snippets;
    }

    private String captionOrNull(byte[] pngBytes) {
        if (imageVisionService == null) {
            return null;
        }
        try {
            VisionResult result = imageVisionService.caption(VisionRequest.builder()
                    .imageBytes(pngBytes)
                    .mimeType("image/png")
                    .build());
            return result == null ? null : result.getCaption();
        } catch (Exception e) {
            // Non-fatal: per-image vision failures should not abort the rest of the doc.
            log.debug("[PdfImage] vision call failed: {}", e.getMessage());
            return null;
        }
    }

    private static byte[] encodeAsPng(BufferedImage image) throws IOException {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", baos);
            return baos.toByteArray();
        }
    }
}
