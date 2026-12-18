package vip.mate.llm.model;

/** Explicit provider selection. A bare model ID may itself contain slashes. */
public record AgentModelPin(String provider, String modelName) {

    public static AgentModelPin parse(String value) {
        if (value == null || !value.startsWith("@")) return null;
        int separator = value.indexOf('/');
        if (separator <= 1) return null;
        return new AgentModelPin(value.substring(1, separator), value.substring(separator + 1));
    }

    public boolean matches(ModelConfigEntity model) {
        return model != null && provider.equals(model.getProvider()) && modelName.equals(model.getModelName());
    }
}
