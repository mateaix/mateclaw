package vip.mate.agentgraph.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vip.mate.agentgraph.engine.AgentGraphExecutor;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AgentGraphProperties.class)
public class AgentGraphConfiguration {

    // A wrapper keeps this pool out of Spring's default async executor selection.
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
    AgentGraphExecutor agentGraphExecutor(AgentGraphProperties properties) {
        return new AgentGraphExecutor(properties.execution());
    }
}
