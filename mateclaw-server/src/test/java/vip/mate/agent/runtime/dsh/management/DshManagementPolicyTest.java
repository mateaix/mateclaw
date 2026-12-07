package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DshManagementPolicyTest {
    @TempDir Path root;

    @Test void defaultsAreReadOnlyAndPolicySurvivesRecreation() {
        var directory = root.resolve("absent");
        var policy = new DshManagementPolicy(directory.toString(), new ObjectMapper());
        assertEquals(new DshManagementPolicy.Values(true, 60, 2), policy.values());
        assertFalse(Files.exists(directory));
        var saved = policy.update(new DshManagementPolicy.Values(false, 15, 4));
        assertEquals(saved, new DshManagementPolicy(directory.toString(), new ObjectMapper()).values());
    }

    @Test void invalidBoundsNeverReplaceSavedPolicy() {
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        var saved = policy.update(new DshManagementPolicy.Values(true, 30, 1));
        for (var invalid : new DshManagementPolicy.Values[]{
                new DshManagementPolicy.Values(true, 4, 2), new DshManagementPolicy.Values(true, 1441, 2),
                new DshManagementPolicy.Values(true, 60, 0), new DshManagementPolicy.Values(true, 60, 5)}) {
            assertThrows(IllegalArgumentException.class, () -> policy.update(invalid));
            assertEquals(saved, policy.values());
        }
    }

    @Test void malformedPersistedPolicyDoesNotSilentlyEnableNewDefaults() throws Exception {
        Files.writeString(root.resolve("management-policy.json"), "{invalid SECRET}");
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        var error = assertThrows(IllegalStateException.class, policy::values);
        assertEquals("dsh.management_policy_invalid", error.getMessage());
    }
}
