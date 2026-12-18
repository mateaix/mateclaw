package vip.mate.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import vip.mate.tool.model3d.Model3dGenerateTool;
import vip.mate.tool.model3d.Model3dGenerationService;
import vip.mate.tool.music.MusicGenerateTool;
import vip.mate.tool.music.MusicGenerationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MediaToolSchemaTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void musicCanOmitLyrics() throws Exception {
        assertOptionalInput(new MusicGenerateTool(mock(MusicGenerationService.class)), "lyrics");
    }

    @Test
    void textTo3dCanOmitReferenceImage() throws Exception {
        assertOptionalInput(new Model3dGenerateTool(mock(Model3dGenerationService.class)), "imageUrl");
    }

    private static void assertOptionalInput(Object tool, String input) throws Exception {
        var callbacks = ToolCallbacks.from(tool);
        assertThat(callbacks).hasSize(1);
        JsonNode schema = MAPPER.readTree(callbacks[0].getToolDefinition().inputSchema());
        assertThat(schema.path("properties").has(input)).isTrue();
        assertThat(schema.path("required").elements()).toIterable().extracting(JsonNode::asText)
                .contains("prompt").doesNotContain(input);
    }
}
