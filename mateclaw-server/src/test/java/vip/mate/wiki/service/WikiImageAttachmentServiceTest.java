package vip.mate.wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vip.mate.wiki.WikiProperties;
import vip.mate.wiki.model.WikiRawMaterialEntity;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WikiImageAttachmentServiceTest {
    @TempDir Path temp;

    @Test
    void keepsOriginalImageWithoutVisionAndReusesStableAsset() throws Exception {
        var service = service();
        var raw = pdfRaw();
        String enriched = service.enrich(raw, "PDF body");
        var match = Pattern.compile("/images/([a-f0-9]{64}\\.png)").matcher(enriched);
        assertThat(match.find()).isTrue();
        String filename = match.group(1);
        assertThat(enriched).contains("![PDF 第 1 页图片 1](/api/v1/wiki/knowledge-bases/7/raw/9/images/");
        assertThat(service.read(7L, 9L, filename)).isNotEmpty();
        assertThat(service.enrich(raw, enriched)).isEqualTo(enriched);
        assertThat(service.enrich(raw, "PDF body")).isEqualTo(enriched);
        assertThatThrownBy(() -> service.read(8L, 9L, filename)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> service.read(7L, 10L, filename)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> service.read(7L, 9L, "../manifest.json")).isInstanceOf(Exception.class);
        service.delete(7L, 9L);
        assertThatThrownBy(() -> service.read(7L, 9L, filename)).isInstanceOf(Exception.class);
        assertThat(Files.exists(Path.of(raw.getSourcePath()))).isTrue();
    }

    @Test
    void refusesSymlinkedAttachmentDirectory() throws Exception {
        var service = service();
        var raw = pdfRaw();
        Path images = temp.resolve("uploads/.wiki-images");
        Files.createDirectories(images.getParent());
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.createSymbolicLink(images, outside);
        assertThatThrownBy(() -> service.enrich(raw, "text")).isInstanceOf(Exception.class);
        try (var files = Files.list(outside)) { assertThat(files.count()).isZero(); }
    }

    private WikiImageAttachmentService service() {
        var properties = new WikiProperties();
        properties.setUploadDir(temp.resolve("uploads").toString());
        return new WikiImageAttachmentService(properties, new PdfImageExtractor(null), new ObjectMapper());
    }

    private WikiRawMaterialEntity pdfRaw() throws Exception {
        Path file = temp.resolve("input.pdf");
        try (var document = new PDDocument()) {
            var image = LosslessFactory.createFromImage(document, new BufferedImage(160, 160, BufferedImage.TYPE_INT_RGB));
            for (int i = 0; i < 2; i++) {
                var page = new PDPage(); document.addPage(page);
                try (var stream = new PDPageContentStream(document, page)) { stream.drawImage(image, 20, 20); }
            }
            document.save(file.toFile());
        }
        var raw = new WikiRawMaterialEntity();
        raw.setId(9L); raw.setKbId(7L); raw.setSourceType("pdf"); raw.setSourcePath(file.toString());
        return raw;
    }
}
