package vip.mate.wiki.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.http.CacheControl;
import vip.mate.exception.MateClawException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.wiki.service.WikiImageAttachmentService;
import vip.mate.wiki.service.WikiKnowledgeBaseService;
import vip.mate.wiki.service.WikiRawMaterialService;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.io.IOException;
import java.nio.file.NoSuchFileException;

@RestController
@RequestMapping("/api/v1/wiki")
@RequiredArgsConstructor
public class WikiImageController {
    private final WikiKnowledgeBaseService kbService;
    private final WikiRawMaterialService rawService;
    private final WikiImageAttachmentService images;

    @RequireWorkspaceRole("viewer")
    @GetMapping("/knowledge-bases/{kbId}/raw/{rawId}/images/{filename}")
    public ResponseEntity<byte[]> image(@PathVariable Long kbId, @PathVariable Long rawId,
            @PathVariable String filename,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspaceId) throws IOException {
        var kb = kbService.getById(kbId);
        if (kb == null) return ResponseEntity.notFound().build();
        long currentWorkspace = workspaceId == null ? 1L : workspaceId;
        if (kb.getWorkspaceId() != null && kb.getWorkspaceId() != currentWorkspace)
            throw new MateClawException("err.common.wrong_workspace", 403, "资源不属于当前工作区");
        var raw = rawService.getById(rawId);
        if (raw == null || !kbId.equals(raw.getKbId())) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                    .cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                    .body(images.read(kbId, rawId, filename));
        } catch (NoSuchFileException missing) {
            return ResponseEntity.notFound().build();
        }
    }
}
