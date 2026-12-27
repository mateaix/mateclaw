package vip.mate.team.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.auth.service.AuthService;
import vip.mate.common.result.R;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.service.TeamTemplateCatalog;
import vip.mate.team.service.TeamTemplateCatalog.Entry;
import vip.mate.team.service.TeamTemplateService;
import vip.mate.team.service.TeamTemplateService.Request;
import vip.mate.team.service.TeamTemplateService.Role;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.security.Principal;
import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/v1/teams/templates")
@RequiredArgsConstructor
public class TeamTemplateController {
    private final TeamTemplateService template;
    private final AuthService auth;

    private final TeamTemplateCatalog catalog;

    @GetMapping
    @RequireWorkspaceRole("admin")
    public R<List<Entry>> list(@RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace, Locale locale) {
        return R.ok(catalog.list(workspace, "zh".equals(locale.getLanguage())));
    }

    @GetMapping("/{key}")
    @RequireWorkspaceRole("admin")
    public R<List<Role>> preview(@PathVariable String key, @RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace,
                                 Locale locale) {
        return R.ok(template.preview(workspace, key, "zh".equals(locale.getLanguage())));
    }

    @PostMapping("/{key}")
    @RequireWorkspaceRole("admin")
    public R<AgentTeamEntity> apply(@PathVariable String key, @RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace,
                                    @RequestBody Request request, Principal principal, Locale locale) {
        String username = principal.getName();
        return R.ok(template.apply(workspace, auth.findByUsername(username).getId(), username, key,
                "zh".equals(locale.getLanguage()), request));
    }
}
