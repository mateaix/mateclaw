package vip.mate.team.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.auth.service.AuthService;
import vip.mate.common.result.R;
import vip.mate.team.model.TeamRunView;
import vip.mate.team.service.TeamEventChannel;
import vip.mate.team.service.TeamRunStaffingService;
import vip.mate.team.service.TeamRunStaffingService.Options;
import vip.mate.team.service.TeamRunStaffingService.Selection;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.security.Principal;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/team-runs/{runId}/staffing")
@RequiredArgsConstructor
public class TeamRunStaffingController {
    private final TeamRunStaffingService staffing;
    private final TeamEventChannel events;
    private final AuthService auth;

    @GetMapping
    @RequireWorkspaceRole("admin")
    public R<Options> options(@PathVariable Long runId, @RequestParam String subject,
                              @RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace) {
        return R.ok(staffing.options(workspace, runId, subject));
    }

    @PostMapping
    @RequireWorkspaceRole("admin")
    public R<TeamRunView> assign(@PathVariable Long runId, @RequestBody Selection selection, Principal principal,
                                 @RequestHeader(value = "X-Workspace-Id", defaultValue = "1") Long workspace) {
        String username = principal.getName();
        TeamRunView run = staffing.assign(workspace, runId, selection, auth.findByUsername(username).getId(), username);
        events.publishRunEvent(run, "team_run_updated", Map.of());
        return R.ok(run);
    }
}
