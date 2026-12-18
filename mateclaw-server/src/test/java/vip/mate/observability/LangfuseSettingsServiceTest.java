package vip.mate.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.common.net.SsrfProperties;
import vip.mate.exception.MateClawException;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.observability.LangfuseSettings.Request;
import vip.mate.observability.LangfuseSettings.Scope;
import vip.mate.system.repository.SystemSettingMapper;
import vip.mate.system.service.SettingCrypto;
import vip.mate.system.service.SystemSettingService;
import vip.mate.workspace.core.model.WorkspaceEntity;
import vip.mate.workspace.core.repository.WorkspaceMapper;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LangfuseSettingsServiceTest {
    private final SystemSettingService rows = mock(SystemSettingService.class);
    private final WorkspaceMapper workspaces = mock(WorkspaceMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SettingCrypto crypto = new SettingCrypto("test-key");
    private final AgentMapper agents = mock(AgentMapper.class);

    private LangfuseSettingsService service() {
        when(workspaces.selectById(1L)).thenReturn(new WorkspaceEntity());
        when(workspaces.selectById(2L)).thenReturn(new WorkspaceEntity());
        return new LangfuseSettingsService(rows, mock(SystemSettingMapper.class), workspaces, agents,
                crypto, json, new SsrfProperties());
    }

    private Request request(String version, String host, String secret) {
        return new Request(1, version, true, host, "pk-test", secret, Scope.SELECTED, Set.of(), Content.NONE);
    }

    @Test
    void isolatedEncryptedRoundTripRetainsSecretOnlyOnSameProject() throws Exception {
        var stored = new AtomicReference<String>();
        String key = "langfuse.config.workspace.1";
        when(rows.getString(key, null)).thenAnswer(call -> stored.get());
        doAnswer(call -> {
            stored.set(call.getArgument(1));
            return null;
        }).when(rows).saveString(eq(key), anyString(), anyString());
        var service = service();
        String host = "http://127.0.0.1:3000";
        var initial = request("", host + "/", "sk-original");
        assertThat(service.current(1).enabled()).isFalse();
        var saved = service.save(1, initial, true);
        assertThat(saved.allows(101)).isFalse();
        assertThat(crypto.isEncrypted(stored.get())).isTrue();
        assertThat(stored.get()).doesNotContain("sk-original");
        assertThat(json.writeValueAsString(saved.view())).contains("hasSecret").doesNotContain("sk-original", "secretKey");
        assertThat(service().current(1)).isEqualTo(saved);
        assertThat(service.current(2)).isEqualTo(LangfuseSettings.disabled(2));
        assertThat(service.prepare(1, request(saved.version(), host, ""), false).secretKey()).isEqualTo("sk-original");
        assertThatThrownBy(() -> service.prepare(2, initial, true)).isInstanceOf(MateClawException.class);
        assertThatThrownBy(() -> service.prepare(1, initial, true)).isInstanceOf(MateClawException.class);
        assertThatThrownBy(() -> service.prepare(1, request(saved.version(), host + "/new", ""), true))
                .isInstanceOf(MateClawException.class);
        assertThatThrownBy(() -> service.prepare(1, request(saved.version(), "http://user@localhost", "new"), true))
                .isInstanceOf(MateClawException.class);
    }

    @Test
    void rejectsForeignAgentsAndUnapprovedLocalDestination() {
        var service = service();
        var request = request("", "http://127.0.0.1:3000", "test");
        assertThatThrownBy(() -> service.save(1, request, false)).isInstanceOf(MateClawException.class);
        when(agents.selectCount(any())).thenReturn(0L);
        var selection = new Request(1, "", true, request.host(), request.publicKey(), request.secretKey(),
                Scope.SELECTED, Set.of(42L), Content.NONE);
        assertThatThrownBy(() -> service.prepare(1, selection, true)).isInstanceOf(MateClawException.class);
    }
}
