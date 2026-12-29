package vip.mate.agentgraph.security;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import vip.mate.agentgraph.model.AgentGraphApiKey;
import vip.mate.agentgraph.model.AgentGraphEnvironment;
import vip.mate.kbopen.auth.TokenHashUtil;
import vip.mate.system.service.SettingCrypto;

/** Secret material never enters the graph definition or the public JSON representation. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class AgentGraphSecrets {
    private final SettingCrypto crypto;
    private final TokenHashUtil tokens;

    public void setSecret(AgentGraphEnvironment variable, String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("An environment secret must not be blank");
        }
        variable.setSensitiveFlag(true);
        variable.setPlainValue(null);
        variable.setEncryptedValue(crypto.encrypt(plaintext));
    }

    public void setKeyDigest(AgentGraphApiKey key, String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("An API key must not be blank");
        }
        key.setKeyHash(tokens.hash(plaintext));
    }
}
