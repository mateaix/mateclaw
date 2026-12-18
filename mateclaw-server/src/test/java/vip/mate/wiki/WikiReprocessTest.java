package vip.mate.wiki;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vip.mate.wiki.service.WikiRawMaterialService;
import vip.mate.wiki.service.WikiPageService;
import vip.mate.wiki.repository.WikiPageMapper;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.wiki.controller.WikiController;
import vip.mate.wiki.model.WikiKnowledgeBaseEntity;
import vip.mate.wiki.model.WikiRawMaterialEntity;
import vip.mate.wiki.repository.WikiKnowledgeBaseMapper;
import vip.mate.wiki.repository.WikiRawMaterialMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:wiki709;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.flyway.enabled=true", "spring.flyway.locations=classpath:db/migration/h2"})
@Transactional
class WikiReprocessTest {
    @Autowired WikiRawMaterialService service;
    @Autowired WikiController controller;
    @Autowired WikiKnowledgeBaseMapper bases;
    @Autowired WikiRawMaterialMapper raws;

    @Autowired WikiPageService pages;
    @Autowired WikiPageMapper pageMapper;

    @Test
    void successfulRefreshOnlyRetiresUnchangedExclusiveAiPages() {
        var kb = new WikiKnowledgeBaseEntity();
        kb.setName("replacement709");
        kb.setWorkspaceId(1L);
        bases.insert(kb);
        Long id = kb.getId();
        for (String slug : List.of("obsolete", "edited", "shared", "locked", "current", "late", "joined", "system")) {
            pages.createPage(id, slug, slug, "old", "old", "[71]", slug.equals("system") ? "system" : "concept");
        }
        pages.updatePageManually(id, "edited", "user text", "user summary");
        pages.mergeSourceLineage(pages.getBySlug(id, "shared").getId(), 72L, "other");
        var locked = pages.getBySlug(id, "locked");
        locked.setLocked(1);
        pageMapper.updateById(locked);
        var snapshot = pages.refreshCandidates(id, 71L);
        assertEquals(4, snapshot.size());
        assertEquals(0, pages.getBySlug(id, "obsolete").getArchived());
        pages.updatePageByAi(id, "current", "new", "new", 71L);
        pages.updatePageManually(id, "late", "late edit", "manual");
        pages.mergeSourceLineage(pages.getBySlug(id, "joined").getId(), 72L, "other");
        pages.updatePageByAi(id, "shared", "replacement", "new", 71L);
        pages.updatePageByAi(id, "locked", "replacement", "new", 71L);
        assertEquals(1, pages.archiveSuperseded(id, 71L, snapshot));
        assertEquals(1, pages.getBySlug(id, "obsolete").getArchived());
        assertEquals(7, pages.listByKbId(id).size());
        assertEquals("user text", pages.getBySlug(id, "edited").getContent());
        assertEquals("late edit", pages.getBySlug(id, "late").getContent());
        assertEquals("old", pages.getBySlug(id, "locked").getContent());
        assertEquals("old", pages.getBySlug(id, "shared").getContent());
        assertEquals("new", pages.getBySlug(id, "current").getContent());
        assertEquals(2, pages.listBySourceRawId(id, 72L).size());
    }

    @Test
    void manualReprocessInvalidatesBothCachesBeforeWorkerStarts(@TempDir Path directory) throws IOException {
        var kb = new WikiKnowledgeBaseEntity();
        kb.setName("reprocess709");
        kb.setWorkspaceId(1L);
        bases.insert(kb);
        Path source = Files.writeString(directory.resolve("sample.html"), "<html><body>fresh709</body></html>");
        var single = file(kb.getId(), source, "completed");
        var batch = file(kb.getId(), source, "completed");
        var active = file(kb.getId(), source, "processing");
        controller.reprocessRaw(kb.getId(), single, true, 1L);
        var result = controller.batchReprocessRaw(kb.getId(),
                Map.of("ids", List.of(batch.toString(), active.toString()), "force", true), 1L);
        assertEquals(1, result.getData().get("processed"));
        assertEquals(1, result.getData().get("skipped"));
        assertEquals("processing", raws.selectById(active).getProcessingStatus());
        for (Long id : List.of(single, batch)) {
            var queued = raws.selectById(id);
            assertEquals("pending", queued.getProcessingStatus());
            assertEquals("abc", queued.getContentHash());
            assertNull(queued.getLastProcessedHash());
            assertNull(queued.getExtractedText());
            service.getTextContent(queued);
            assertEquals("fresh709", raws.selectById(id).getExtractedText().strip());
        }
    }

    private Long file(Long kb, Path source, String status) {
        var raw = new WikiRawMaterialEntity();
        raw.setKbId(kb);
        raw.setTitle("sample.html");
        raw.setSourceType("html");
        raw.setSourcePath(source.toString());
        raw.setContentHash("abc");
        raw.setLastProcessedHash("abc");
        raw.setExtractedText("stale");
        raw.setProcessingStatus(status);
        raws.insert(raw);
        return raw.getId();
    }
}
