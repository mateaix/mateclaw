package vip.mate.skill.service;

/** Internal learning outcome; the model-facing tool keeps its existing text protocol. */
public record SkillLearningResult(Status status, String message) {
    public enum Status { APPLIED, DEFERRED, REJECTED }
    public boolean applied() { return status == Status.APPLIED; }

    /** Strict compatibility adapter: only the tool's affirmative mutation response is applied. */
    public static SkillLearningResult fromToolResponse(String action, String name, String response) {
        String verb = "create".equals(action) ? "created" : "patch".equals(action) ? "patched" : null;
        boolean applied = verb != null && response != null && response.startsWith(
                "Skill '" + name + "' " + verb + " successfully (security scan: PASSED).");
        // The legacy governance channel persists a suggestion rather than changing the skill.
        // Keep that transaction committed while clearly reporting that nothing was applied.
        boolean suggested = response != null && response.startsWith("Error:")
                && java.util.regex.Pattern.compile("; suggestion [0-9]+ saved for user review \\(not applied\\)$")
                        .matcher(response).find();
        return new SkillLearningResult(applied ? Status.APPLIED : suggested ? Status.DEFERRED : Status.REJECTED, response);
    }
}
