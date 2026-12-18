package vip.mate.llm.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelInfoDTO;
import vip.mate.llm.model.ModelProviderEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ModelDiscoveryCatalogTest {
    @Test
    void deduplicatesBeforeProbingAndPreservesProviderOrderAndCase() {
        var first = new ModelInfoDTO(" vendor/chat ", "First alias");
        var second = new ModelInfoDTO("vendor/Chat", "Separate model");
        var models = ModelDiscoveryService.uniqueModels(List.of(first, second,
                new ModelInfoDTO("vendor/chat", "Repeated"), new ModelInfoDTO(" ", "Invalid")));
        assertEquals(List.of(first, second), models);
        assertEquals("vendor/chat", first.getId());
    }

    @Test
    void batchImportCountsOnlyDistinctNewChatIds() {
        var providers = mock(ModelProviderService.class);
        var configs = mock(ModelConfigService.class);
        var provider = new ModelProviderEntity();
        provider.setChatModel("OpenAIChatModel");
        when(providers.getProviderConfig("gateway")).thenReturn(provider);
        var existing = new ModelConfigEntity();
        existing.setModelName("existing");
        when(configs.listModelsByProvider("gateway")).thenReturn(List.of(existing));
        var service = new ModelDiscoveryService(providers, configs, new ObjectMapper(), null);
        int added = service.batchAddModels("gateway",
                List.of("existing ", "vendor/chat", " vendor/chat ", "text-embedding-3-large", ""));
        assertEquals(1, added);
        verify(configs).listModelsByProvider("gateway");
        verify(configs).addModelToProvider("gateway", "vendor/chat", "vendor/chat", false);
        verifyNoMoreInteractions(configs);
    }
}
