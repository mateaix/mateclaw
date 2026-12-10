package vip.mate.wiki.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.wiki.model.WikiKnowledgeBaseEntity;
import vip.mate.wiki.model.WikiRawMaterialEntity;
import vip.mate.wiki.repository.WikiKnowledgeBaseMapper;
import vip.mate.wiki.repository.WikiRawMaterialMapper;
import vip.mate.wiki.repository.WikiPageMapper;
import vip.mate.wiki.repository.WikiChunkMapper;
import vip.mate.wiki.repository.WikiPageCitationMapper;
import vip.mate.wiki.repository.WikiProcessingJobMapper;
import java.util.List;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import vip.mate.wiki.model.WikiPageEntity;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

class WikiKnowledgeBaseImageCleanupTest {
    @Test
    void deletingKnowledgeBaseRemovesItsRawImageAssets() throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "image-test"), WikiPageEntity.class);
        var bases = mock(WikiKnowledgeBaseMapper.class);
        var raws = mock(WikiRawMaterialMapper.class);
        var images = mock(WikiImageAttachmentService.class);
        var service = new WikiKnowledgeBaseService(bases, raws, mock(WikiPageMapper.class),
                mock(WikiChunkMapper.class), mock(WikiPageCitationMapper.class),
                mock(WikiProcessingJobMapper.class), mock(AgentMapper.class));
        ReflectionTestUtils.setField(service, "imageAttachments", images);
        var kb = new WikiKnowledgeBaseEntity(); kb.setId(7L);
        var raw = new WikiRawMaterialEntity(); raw.setId(9L); raw.setKbId(7L);
        when(bases.selectById(7L)).thenReturn(kb);
        when(raws.selectList(any())).thenReturn(List.of(raw));
        service.delete(7L);
        verify(images).delete(7L, 9L);
    }
}
