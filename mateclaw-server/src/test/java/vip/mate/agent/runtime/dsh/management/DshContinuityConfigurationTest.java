package vip.mate.agent.runtime.dsh.management;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.system.service.SystemSettingService;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DshContinuityConfigurationTest {
    @TempDir Path root;
    @Test void oldGenerationIgnoresNewerGlobalContinuityDefaults() {
        var settings = mock(SystemSettingService.class);
        when(settings.getString("dsh.reasoning_effort", null)).thenReturn("high");
        when(settings.getString("dsh.session_mode", null)).thenReturn("resume");
        var generations = mock(DshGenerationStore.class);
        when(generations.root()).thenReturn(root);
        when(generations.activeValues()).thenReturn(Map.of("dsh.profile", "sdk"));
        var service = new DshRuntimeConfigService(settings, "", "", "", "", "", "");
        ReflectionTestUtils.setField(service, "generations", generations);
        assertEquals("fresh", service.resolve().sessionMode());
        assertEquals("inherit", service.resolve().reasoningEffort());
    }

    @Test void managedOptionsAreWrittenIntoTheRevisionedGenerationSnapshot() {
        var generations = mock(DshGenerationStore.class);
        when(generations.root()).thenReturn(root);
        when(generations.activeValues()).thenReturn(Map.of("dsh.profile", "sdk"));
        when(generations.revision()).thenReturn("r1");
        var service = new DshRuntimeConfigService(mock(SystemSettingService.class), "", "", "", "", "", "");
        ReflectionTestUtils.setField(service, "generations", generations);
        service.save(Map.of("dsh.session_mode", "resume", "dsh.reasoning_effort", "low"));
        verify(generations).updateActiveValues(argThat(snapshot -> "resume".equals(snapshot.get("dsh.session_mode"))
                && "low".equals(snapshot.get("dsh.reasoning_effort"))), eq("r1"));
    }
}
