package vip.mate.agentgraph.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.openapi.OpenKeys.Client;
import vip.mate.common.result.R;

import java.io.IOException;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = {"enabled", "open-api.enabled"}, havingValue = "true")
class OpenSecurity {
    static final String BASE = "/api/v1/open/agent-graphs";
    static final String CLIENT = "agentGraphClient";

    @Bean
    @Order(1)
    SecurityFilterChain graphKeyChain(HttpSecurity http, OpenKeys keys, ObjectMapper mapper) throws Exception {
        // This chain has no JWT/PAT fallback. Never promote an API key to a workspace login.
        var filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                res.setHeader("Cache-Control", "no-store");
                Client client;
                try {
                    client = keys.authenticate(req.getHeader("Authorization"));
                    String workspace = req.getHeader("X-Workspace-Id");
                    if (workspace != null && !workspace.equals(Long.toString(client.workspace()))) {
                        keys.audit(client, "workspaceDenied", 403);
                        throw new AgentGraphProblem(403, "workspaceDenied", null, "workspace");
                    }
                } catch (AgentGraphProblem error) {
                    res.setStatus(error.getStatus());
                    if (error.getStatus() == 429) res.setHeader("Retry-After", "60");
                    if (error.getStatus() == 401) res.setHeader("WWW-Authenticate", "Bearer");
                    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    mapper.writeValue(res.getOutputStream(), R.fail(error.getStatus(), error.getMessage()));
                    return;
                }
                req.setAttribute(CLIENT, client);
                try {
                    chain.doFilter(req, res);
                } finally {
                    Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                    String path = pattern == null ? "" : pattern.toString();
                    // Only persist an allowlisted operation, never a URL, query, credential or payload.
                    String operation = switch (path.substring(path.lastIndexOf('/') + 1)) {
                        case "agent-graphs" -> "list";
                        case "chat" -> "chat";
                        case "stream" -> "stream";
                        case "runs" -> "submit";
                        case "{runId}" -> "query";
                        case "resume" -> "resume";
                        case "stop" -> "stop";
                        case "messages" -> "history";
                        default -> "unknown";
                    };
                    keys.audit(client, operation, res.getStatus());
                }
            }
        };
        return http.securityMatcher(BASE, BASE + "/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(filter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a.anyRequest().access((auth, ctx) ->
                        new AuthorizationDecision(ctx.getRequest().getAttribute(CLIENT) instanceof Client)))
                .build();
    }
}
