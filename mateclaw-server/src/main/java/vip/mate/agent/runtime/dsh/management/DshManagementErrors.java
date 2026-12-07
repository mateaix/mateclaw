package vip.mate.agent.runtime.dsh.management;

import java.util.regex.Pattern;

/** Public, actionable diagnostics never include raw process or provider exception text. */
final class DshManagementErrors {
    private static final Pattern CODE = Pattern.compile("^(dsh\\.[a-z_]+)(?::|$)");
    private DshManagementErrors() {}

    record Failure(String code, int status, String message) {}

    static Failure from(Exception error) {
        var match = CODE.matcher(error.getMessage() == null ? "" : error.getMessage());
        String code = match.find() ? match.group(1) : "dsh.operation_failed";
        return switch (code) {
            case "dsh.exact_version_required" -> new Failure(code, 400, "Enter an exact version such as 0.2.3-alpha.4, not a tag or version range.");
            case "dsh.unsupported_version" -> new Failure(code, 400, "Add the exact official npm version to the catalog before installing it.");
            case "dsh.stale_configuration", "dsh.idempotency_conflict" -> new Failure(code, 409, "Configuration changed. Refresh the runtime status and retry the operation.");
            case "dsh.rollback_unavailable", "dsh.rollback_generation_changed" -> new Failure(code, 409, "This operation no longer matches the active generation. Refresh history and select the current rollback target.");
            case "dsh.upgrade_in_progress", "dsh.home_busy" -> new Failure(code, 409, "A runtime task or upgrade is still active. Wait for it to finish before retrying.");
            case "dsh.operation_missing" -> new Failure(code, 404, "The saved operation was not found. Refresh upgrade history.");
            case "dsh.official_registry_unavailable" -> new Failure(code, 503, "Could not read the official npm release. Check the exact version and registry connectivity.");
            case "dsh.install_failed", "dsh.node_version_unverified", "dsh.install_timeout" -> new Failure(code, 500, "Installation failed. Check Node.js/npm compatibility, network access and disk space; the active version was retained.");
            case "dsh.install_script_policy_required" -> new Failure(code, 400, "This release requires an unreviewed dependency install script. Ask an administrator to review its lifecycle policy.");
            case "dsh.candidate_handshake_failed" -> new Failure(code, 500, "Candidate SDK initialization failed. Check Node.js and runtime configuration; the active version was retained.");
            case "dsh.candidate_model_check_failed" -> new Failure(code, 500, "Candidate model test failed. Check model credentials and endpoint; the active version was retained.");
            case "dsh.drain_timeout" -> new Failure(code, 409, "Active runtime tasks did not finish in time. Wait for them to finish and retry the upgrade.");
            default -> new Failure(code, 500, "Runtime operation could not complete. Review the configuration and server diagnostics before retrying.");
        };
    }
}
