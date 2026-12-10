package vip.mate.wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.system.featureflag.FeatureFlagService;
import vip.mate.tool.builtin.DocumentExtractTool;
import vip.mate.tool.image.vision.ImageVisionService;
import vip.mate.wiki.WikiProperties;
import vip.mate.wiki.controller.WikiImageController;
import vip.mate.wiki.job.WikiModelRoutingService;
import vip.mate.wiki.metrics.WikiMetrics;
import vip.mate.wiki.model.WikiChunkEntity;
import vip.mate.wiki.model.WikiKnowledgeBaseEntity;
import vip.mate.wiki.model.WikiPageEntity;
import vip.mate.wiki.model.WikiRawMaterialEntity;
import vip.mate.wiki.repository.WikiChunkMapper;
import vip.mate.wiki.repository.WikiRawMaterialMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WikiPdfImagePipelineTest {
    @TempDir Path temp;

    @Test
    void realPdfImageSurvivesTextExtractionAndModelOmissionAndCanBeRead() throws Exception {
        Path pdf = temp.resolve("source.pdf");
        try (var document = new PDDocument()) {
            var page = new PDPage(); document.addPage(page);
            var image = LosslessFactory.createFromImage(document, new BufferedImage(180, 180, BufferedImage.TYPE_INT_RGB));
            try (var content = new PDPageContentStream(document, page)) { content.drawImage(image, 20, 20); }
            document.save(pdf.toFile());
        }
        var properties = new WikiProperties(); properties.setUploadDir(temp.resolve("uploads").toString());
        var json = new ObjectMapper();
        var images = new WikiImageAttachmentService(properties, new PdfImageExtractor(null), json);
        var raw = new WikiRawMaterialEntity(); raw.setId(9L); raw.setKbId(7L);
        raw.setSourceType("pdf"); raw.setSourcePath(pdf.toString());
        var raws = mock(WikiRawMaterialMapper.class); when(raws.selectById(9L)).thenReturn(raw);
        var document = mock(DocumentExtractTool.class);
        when(document.extractTrustedDocument(anyString(), any())).thenReturn("{\"success\":true,\"text\":\"Revenue chart in source document\"}");
        var bases = mock(WikiKnowledgeBaseService.class);
        var rawService = new WikiRawMaterialService(raws, bases, properties, mock(ApplicationEventPublisher.class),
                document, mock(WikiChunkService.class), mock(ImageVisionService.class),
                new PdfImageExtractor(null), mock(FeatureFlagService.class));
        ReflectionTestUtils.setField(rawService, "imageAttachments", images);
        String evidence = new WikiContentNormalizer().normalize("pdf", rawService.getTextContent(raw));
        assertThat(evidence).contains("Revenue chart", "/raw/9/images/");
        var retriever = mock(HybridRetriever.class);
        when(retriever.searchChunks(7L, "Revenue", 8)).thenReturn(List.of(new HybridRetriever.ChunkHit(11L, 9L, "Revenue", 1f)));
        var chunkMapper = mock(WikiChunkMapper.class);
        var chunk = new WikiChunkEntity(); chunk.setId(11L); chunk.setContent(evidence);
        when(chunkMapper.selectById(11L)).thenReturn(chunk);
        var pages = mock(WikiPageService.class);
        var saved = new WikiPageEntity(); saved.setId(17L);
        when(pages.createPage(eq(7L), eq("revenue"), anyString(), anyString(), anyString(), isNull())).thenReturn(saved);
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("{\"title\":\"Revenue\",\"summary\":\"Chart\",\"content\":\"The model omitted the figure.\"}")))));
        var routing = mock(WikiModelRoutingService.class);
        when(routing.buildChatModel(any())).thenReturn(model);
        var compile = new WikiCompileService(retriever, chunkMapper, pages, mock(WikiCitationService.class), json, mock(WikiMetrics.class));
        ReflectionTestUtils.setField(compile, "modelRoutingService", routing);
        compile.compilePage(7L, "Revenue", "revenue", 8);
        var published = ArgumentCaptor.forClass(String.class);
        verify(pages).createPage(eq(7L), eq("revenue"), anyString(), published.capture(), anyString(), isNull());
        var filename = Pattern.compile("/images/([a-f0-9]{64}\\.png)").matcher(published.getValue());
        assertThat(filename.find()).isTrue();
        var kb = new WikiKnowledgeBaseEntity(); kb.setId(7L); kb.setWorkspaceId(2L);
        when(bases.getById(7L)).thenReturn(kb);
        var response = new WikiImageController(bases, rawService, images).image(7L, 9L, filename.group(1), 2L);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(ImageIO.read(new ByteArrayInputStream(response.getBody())).getWidth()).isEqualTo(180);
    }
}
