package vip.mate.wiki.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WikiImageReferencesTest {
    private final String source = "![PDF 第 1 页图片 1](" + WikiImageAttachmentService.prefix(7L, 9L)
            + "a".repeat(64) + ".png)";

    @Test
    void restoresOmittedEvidenceImageWithoutRepeatingExistingReference() {
        String retained = WikiImageReferences.preserve("Page body", source);
        assertThat(retained).contains("Page body", source);
        assertThat(WikiImageReferences.preserve(retained, source)).isEqualTo(retained);
    }

    @Test
    void rejectsInventedOrForeignManagedImagesButKeepsExternalMarkdown() {
        String forged = "![forged](" + WikiImageAttachmentService.prefix(8L, 10L) + "b".repeat(64) + ".png)";
        String external = "![external](https://example.test/image.png)";
        assertThat(WikiImageReferences.preserve(forged + external, source))
                .contains(source, external).doesNotContain("/knowledge-bases/8/");
    }

    @Test
    void codeSamplesDoNotCountAsDisplayedImagesAndHtmlCannotForgeAttachments() {
        String sample = "```markdown\n" + source + "\n```";
        assertThat(WikiImageReferences.preserve(sample, source)).endsWith(source + "\n");
        String forged = "<img src=\"" + WikiImageAttachmentService.prefix(8L, 10L) + "b".repeat(64) + ".png\">";
        assertThat(WikiImageReferences.preserve(forged, source)).doesNotContain("/knowledge-bases/8/");
    }
}
