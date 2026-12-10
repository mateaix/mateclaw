package vip.mate.wiki.service;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.system.featureflag.FeatureFlagService;
import vip.mate.tool.builtin.DocumentExtractTool;
import vip.mate.tool.image.vision.ImageVisionService;
import vip.mate.wiki.WikiProperties;
import vip.mate.wiki.model.WikiRawMaterialEntity;
import vip.mate.wiki.repository.WikiRawMaterialMapper;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;

class WikiRawMaterialImageAssetsTest {
    @Test
    void imageFailureDoesNotBecomeCachedSuccessfulText() throws Exception {
        var mapper = mock(WikiRawMaterialMapper.class);
        var assets = mock(WikiImageAttachmentService.class);
        var document = mock(DocumentExtractTool.class);
        var service = new WikiRawMaterialService(mapper, mock(WikiKnowledgeBaseService.class),
                new WikiProperties(), mock(ApplicationEventPublisher.class), document,
                mock(WikiChunkService.class), mock(ImageVisionService.class), mock(PdfImageExtractor.class),
                mock(FeatureFlagService.class));
        ReflectionTestUtils.setField(service, "imageAttachments", assets);
        var raw = new WikiRawMaterialEntity(); raw.setId(9L); raw.setKbId(7L);
        raw.setSourceType("pdf"); raw.setSourcePath("unavailable.pdf");
        when(document.extractTrustedDocument(anyString(), any())).thenReturn("{\"success\":false}");
        when(assets.enrich(any(), any())).thenThrow(new IOException("temporarily unavailable"));
        assertThat(service.getTextContent(raw)).isNull();
        verify(mapper, never()).updateById(any(WikiRawMaterialEntity.class));
        raw.setExtractedText("cached text");
        assertThat(service.getTextContent(raw)).isEqualTo("cached text");
        assertThat(service.getTextContent(raw)).isEqualTo("cached text");
    }

    @Test
    void cachedPdfGetsImagesEvenWhenVisionIsDisabledAndDeleteCleansAssets() throws Exception {
        var mapper = mock(WikiRawMaterialMapper.class);
        var assets = mock(WikiImageAttachmentService.class);
        var service = new WikiRawMaterialService(mapper, mock(WikiKnowledgeBaseService.class),
                new WikiProperties(), mock(ApplicationEventPublisher.class), mock(DocumentExtractTool.class),
                mock(WikiChunkService.class), mock(ImageVisionService.class), mock(PdfImageExtractor.class),
                mock(FeatureFlagService.class));
        ReflectionTestUtils.setField(service, "imageAttachments", assets);
        var raw = new WikiRawMaterialEntity(); raw.setId(9L); raw.setKbId(7L);
        raw.setSourceType("pdf"); raw.setExtractedText("cached text");
        String enriched = "cached text\n![figure](/api/v1/wiki/knowledge-bases/7/raw/9/images/" + "a".repeat(64) + ".png)";
        when(assets.enrich(raw, "cached text")).thenReturn(enriched);
        when(mapper.selectById(9L)).thenReturn(raw);
        assertThat(service.getTextContent(raw)).isEqualTo(enriched);
        verify(mapper).updateById(any(WikiRawMaterialEntity.class));
        when(mapper.selectById(9L)).thenReturn(raw);
        service.delete(9L);
        verify(assets).delete(7L, 9L);
    }
}
