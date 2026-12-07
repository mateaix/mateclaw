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
            case "dsh.management_policy_invalid" -> new Failure(code, 400, "Use a refresh interval of 5–1440 minutes and check concurrency of 1–4; inspect the persisted policy if it cannot be read.");
            case "dsh.management_policy_unwritable" -> new Failure(code, 500, "The management policy could not be saved. Check the backend installation directory permissions.");
            case "dsh.catalog_refresh_failed", "dsh.catalog_refresh_state_invalid" -> new Failure(code, 503, "Could not refresh the official catalog. The retained versions remain available; check registry connectivity and retry.");
            case "dsh.exact_version_required" -> new Failure(code, 400, "Enter an exact version such as 0.2.3-alpha.4, not a tag or version range.");
            case "dsh.unsupported_version" -> new Failure(code, 400, "Add the exact official npm version to the catalog before installing it.");
            case "dsh.stale_configuration", "dsh.idempotency_conflict" -> new Failure(code, 409, "Configuration changed. Refresh the runtime status and retry the operation.");
            case "dsh.rollback_unavailable", "dsh.rollback_generation_changed" -> new Failure(code, 409, "This operation no longer matches the active generation. Refresh history and select the current rollback target.");
            case "dsh.upgrade_in_progress", "dsh.home_busy" -> new Failure(code, 409, "A runtime task or upgrade is still active. Wait for it to finish before retrying.");
            case "dsh.operation_missing" -> new Failure(code, 404, "The saved operation was not found. Refresh upgrade history.");
            case "dsh.official_registry_unavailable" -> new Failure(code, 503, "Could not read the official npm release. Check the exact version and registry connectivity.");
            case "dsh.node_missing" -> new Failure(code, 400, "Install Node.js and restart the backend so its PATH includes node.");
            case "dsh.npm_missing" -> new Failure(code, 400, "Install npm 11.16.0 or newer and restart the backend so its PATH includes npm.");
            case "dsh.node_version_unverified", "dsh.node_version_unsupported", "dsh.node_range_unsupported" -> new Failure(code, 400, "Use a Node.js version matching the selected release requirements; rerun environment diagnostics after restarting the backend.");
            case "dsh.npm_version_unsupported" -> new Failure(code, 400, "Upgrade npm to 11.16.0 or newer for the managed dependency script policy, then rerun diagnostics.");
            case "dsh.node_timeout", "dsh.npm_timeout" -> new Failure(code, 400, "The runtime version check timed out. Check the backend PATH and executable startup, then rerun diagnostics.");
            case "dsh.npm_version_unverified", "dsh.npm_range_unsupported" -> new Failure(code, 400, "The npm version could not be verified. Use stable npm 11.16.0 or newer and rerun diagnostics.");
            case "dsh.install_root_unverified" -> new Failure(code, 400, "The installation directory could not be inspected. Check backend filesystem permissions and rerun diagnostics.");
            case "dsh.install_root_unwritable" -> new Failure(code, 400, "Give the backend account write access to the managed installation directory, then rerun diagnostics.");
            case "dsh.unsupported_platform" -> new Failure(code, 400, "Use a platform supported by the selected release or configure an independently verified external runtime.");
            case "dsh.install_timeout" -> new Failure(code, 500, "Installation timed out. Check npm registry connectivity and retry; the active version was retained.");
            case "dsh.install_failed" -> new Failure(code, 500, "Installation failed. Check Node.js/npm compatibility, network access and disk space; the active version was retained.");
            case "dsh.install_script_policy_required" -> new Failure(code, 400, "This release requires an unreviewed dependency install script. Ask an administrator to review its lifecycle policy.");
            case "dsh.candidate_handshake_failed" -> new Failure(code, 500, "Candidate SDK initialization failed. Check Node.js and runtime configuration; the active version was retained.");
            case "dsh.candidate_model_check_failed" -> new Failure(code, 500, "Candidate model test failed. Check model credentials and endpoint; the active version was retained.");
            case "dsh.drain_timeout" -> new Failure(code, 409, "Active runtime tasks did not finish in time. Wait for them to finish and retry the upgrade.");
            default -> new Failure(code, 500, "Runtime operation could not complete. Review the configuration and server diagnostics before retrying.");
        };
    }
}
