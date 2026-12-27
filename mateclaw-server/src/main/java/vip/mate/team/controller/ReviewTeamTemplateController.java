package vip.mate.team.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.auth.service.AuthService;
import vip.mate.common.result.R;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.service.ReviewTeamTemplate;
import vip.mate.team.service.ReviewTeamTemplate.Request;
import vip.mate.team.service.ReviewTeamTemplate.Role;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.security.Principal;
import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/v1/teams/templates/proposal-review")
@RequiredArgsConstructor
public class ReviewTeamTemplateController {
    private final ReviewTeamTemplate template;
    private final AuthService auth;

    @GetMapping
    @RequireWorkspaceRole("admin")
    public R<List<Role>> preview(@RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace,
                                 Locale locale) {
        return R.ok(template.preview(workspace, "zh".equals(locale.getLanguage())));
    }

    @PostMapping
    @RequireWorkspaceRole("admin")
    public R<AgentTeamEntity> apply(@RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace,
                                    @RequestBody Request request, Principal principal, Locale locale) {
        String username = principal.getName();
        return R.ok(template.apply(workspace, auth.findByUsername(username).getId(), username,
                "zh".equals(locale.getLanguage()), request));
    }
}
