package vip.mate.wiki.controller;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import vip.mate.exception.MateClawException;
import vip.mate.wiki.model.WikiKnowledgeBaseEntity;
import vip.mate.wiki.model.WikiRawMaterialEntity;
import vip.mate.wiki.service.WikiImageAttachmentService;
import vip.mate.wiki.service.WikiKnowledgeBaseService;
import vip.mate.wiki.service.WikiRawMaterialService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

class WikiImageControllerTest {
    @Test
    void checksWorkspaceAndRawOwnershipBeforeReadingImages() throws Exception {
        var bases = mock(WikiKnowledgeBaseService.class);
        var raws = mock(WikiRawMaterialService.class);
        var assets = mock(WikiImageAttachmentService.class);
        var kb = new WikiKnowledgeBaseEntity(); kb.setId(7L); kb.setWorkspaceId(3L);
        var raw = new WikiRawMaterialEntity(); raw.setId(9L); raw.setKbId(7L);
        when(bases.getById(7L)).thenReturn(kb);
        when(raws.getById(9L)).thenReturn(raw);
        var controller = new WikiImageController(bases, raws, assets);
        assertThatThrownBy(() -> controller.image(7L, 9L, "image.png", 4L))
                .isInstanceOf(MateClawException.class);
        raw.setKbId(8L);
        assertThat(controller.image(7L, 9L, "image.png", 3L).getStatusCode().value()).isEqualTo(404);
        verify(assets, never()).read(any(), any(), any());
        raw.setKbId(7L);
        String filename = "a".repeat(64) + ".png";
        when(assets.read(7L, 9L, filename)).thenReturn(new byte[]{1, 2, 3});
        var response = controller.image(7L, 9L, filename, 3L);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(response.getBody()).containsExactly(1, 2, 3);
    }
}
