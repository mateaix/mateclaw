package vip.mate.workspace.conversation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import vip.mate.memory.identity.MemoryOwnerResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vip.mate.agent.model.AgentEntity;
import vip.mate.approval.ApprovalPlaceholderUtil;
import vip.mate.approval.MetadataDecision;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.approval.model.ToolApprovalEntity;
import vip.mate.approval.repository.ToolApprovalMapper;
import vip.mate.auth.model.UserEntity;
import vip.mate.auth.service.AuthService;
import vip.mate.channel.model.ChannelSessionEntity;
import vip.mate.channel.repository.ChannelSessionMapper;
import vip.mate.task.model.AsyncTaskEntity;
import vip.mate.task.repository.AsyncTaskMapper;
import vip.mate.workspace.conversation.event.ConversationDeletedEvent;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageContentPart;
import vip.mate.workspace.conversation.model.MessageEntity;
import vip.mate.workspace.conversation.repository.ConversationMapper;
import vip.mate.workspace.conversation.repository.MessageMapper;
import vip.mate.workspace.conversation.vo.ConversationVO;
import vip.mate.workspace.conversation.vo.MessageVO;
import vip.mate.workspace.core.service.ChatUploadLocationResolver;
import vip.mate.workspace.core.service.WorkspaceService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Conversation management service (会话管理服务).
 *
 * <p>Owns the full lifecycle of {@link ConversationEntity} and
 * {@link MessageEntity} rows — list / get-or-create / save / rename /
 * pin / delete / compress / approval-state reconciliation — and the
 * cascade of side-tables that hang off a conversation (approvals,
 * async tasks, channel sessions, attachment files, tool-result spill).
 *
 * @author MateClaw Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationService {

    public static final String SYSTEM_USER = "system";

    /**
     * Owner prefix for webchat conversations, written as {@code webchat:<visitorId>}
     * (see {@code WebChatController#webchatUsername}). These rows are owned by an
     * external visitor principal rather than a MateClaw account, so the admin
     * console treats them like {@link #SYSTEM_USER} rows — visible to / manageable
     * by any authenticated user in the workspace. The visitor-facing self-service
     * endpoints keep isolating by the exact owner plus a signed visitor token, so
     * surfacing these rows to the console does not widen a visitor's own access.
     */
    static final String WEBCHAT_OWNER_PREFIX = "webchat:";

    private final ConversationMapper conversationMapper;
    private final MessageMapper messageMapper;
    private final AgentMapper agentMapper;
    private final ObjectMapper objectMapper;
    private final ToolApprovalMapper toolApprovalMapper;
    private final AsyncTaskMapper asyncTaskMapper;
    private final ChannelSessionMapper channelSessionMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final AuthService authService;
    private final WorkspaceService workspaceService;

    /**
     * Resolves the workspace/agent-aware chat-upload directory. The resolver
     * injects {@code AgentService} lazily, which breaks the would-be cycle
     * (agentService → agentGraphBuilder → this → resolver → agentService), so a
     * plain constructor injection here is sufficient.
     */
    private final ChatUploadLocationResolver chatUploadLocationResolver;

    /**
     * Optional spill store. Injected via a setter so the existing @RequiredArgsConstructor
     * stays stable and tests that build the service directly don't need to wire
     * tool-result storage. When present, deleteConversation also purges any spill
     * files this conversation produced so they don't outlive the row that owned them.
     */
    private vip.mate.agent.graph.executor.ToolResultStorage toolResultStorage;

    @Autowired(required = false)
    public void setToolResultStorage(vip.mate.agent.graph.executor.ToolResultStorage toolResultStorage) {
        this.toolResultStorage = toolResultStorage;
    }

    /**
     * List conversations for a user, returned as VOs that include
     * {@code agentName} / {@code agentIcon} / {@code status}.
     *
     * <p>获取用户的会话列表（返回 VO，包含 agentName / agentIcon / status）。
     */
    public List<ConversationVO> listConversations(String username) {
        return listConversations(username, null);
    }

    /**
     * Workspace-scoped variant of {@link #listConversations(String)}.
     *
     * <p>Strict ownership: only the user's own rows. Used by
     * callers that must not see other principals' conversations — notably the
     * webchat visitor self-service path, which scopes to one visitor.
     *
     * <p>获取用户的会话列表（按工作区过滤）。
     */
    public List<ConversationVO> listConversations(String username, Long workspaceId) {
        return listConversations(username, workspaceId, false);
    }

    /**
     * Admin-console variant. Ordinary users only see their own rows. When
     * {@code includeChannelPrincipals} is true, global admins additionally see
     * shared system/channel-principal conversations for inspection. The
     * visitor-facing webchat endpoints keep using the strict overload, so this
     * does not widen a visitor's own access.
     *
     * <p>控制台变体：includeChannelPrincipals 为 true 时额外纳入 webchat 访客会话。
     */
    public List<ConversationVO> listConversations(String username, Long workspaceId,
                                                  boolean includeChannelPrincipals) {
        // Return the current user's conversations. Shared system/channel
        // principals are only surfaced to global admins; otherwise members in
        // the same workspace can see each other's IM/cron conversations (#616).
        //
        // 返回当前用户自己的会话。system/webchat 等共享主体仅对全局管理员展示，
        // 避免同工作区成员互相看到 IM/定时任务会话（#616）。
        boolean includeSharedPrincipals = includeChannelPrincipals && isGlobalAdmin(username);
        LambdaQueryWrapper<ConversationEntity> wrapper = new LambdaQueryWrapper<ConversationEntity>()
                .and(w -> applyOwnerScope(w, username, includeSharedPrincipals))
                .and(this::applyMalformedIdGuard)
                .and(this::applyOrdinaryConversationGuard)
                .isNull(ConversationEntity::getParentConversationId)
                .orderByDesc(ConversationEntity::getPinned)
                .orderByDesc(ConversationEntity::getLastActiveTime);
        if (workspaceId != null) {
            wrapper.eq(ConversationEntity::getWorkspaceId, workspaceId);
        }
        List<ConversationEntity> entities = conversationMapper.selectList(wrapper);

        if (entities.isEmpty()) {
            return List.of();
        }

        // Batch-load associated Agent rows to avoid N+1 queries.
        // 批量查询关联的 Agent 信息，避免 N+1 查询。
        List<Long> agentIds = entities.stream()
                .filter(e -> e.getAgentId() != null)
                .map(ConversationEntity::getAgentId)
                .distinct()
                .collect(Collectors.toList());

        Map<Long, AgentEntity> agentMap = agentIds.isEmpty()
                ? Map.of()
                : agentMapper.selectBatchIds(agentIds).stream()
                        .collect(Collectors.toMap(AgentEntity::getId, a -> a));

        // Map entities to VOs and enrich with agentName / agentIcon / status.
        // 转换为 VO，补充 agentName / agentIcon / status。
        return entities.stream()
                .map(entity -> {
                    AgentEntity agent = entity.getAgentId() != null
                            ? agentMap.get(entity.getAgentId())
                            : null;
                    String agentName = agent != null ? agent.getName() : null;
                    String agentIcon = agent != null ? agent.getIcon() : null;
                    return ConversationVO.from(entity, agentName, agentIcon);
                })
                .collect(Collectors.toList());
    }

    /**
     * Apply the owner-scope predicate onto a (nested) wrapper: always the user's
     * own rows; when {@code includeSharedPrincipals} is true, also shared
     * {@link #SYSTEM_USER} and external channel-principal rows ({@code webchat:%}).
     * Kept as one helper so the list and page queries stay in lockstep.
     */
    private void applyOwnerScope(LambdaQueryWrapper<ConversationEntity> w,
                                 String username, boolean includeSharedPrincipals) {
        w.eq(ConversationEntity::getUsername, username);
        if (includeSharedPrincipals) {
            w.or().eq(ConversationEntity::getUsername, SYSTEM_USER)
                    .or().likeRight(ConversationEntity::getUsername, WEBCHAT_OWNER_PREFIX);
        }
    }

    /**
     * Exclude rows whose conversationId ends in ":" — malformed (e.g.
     * {@code webchat:<key8>:} with empty visitorId, from older versions).
     * Showing them in the console surfaces threads that 500/403 on open
     * because the trailing ":" makes some reverse proxies strip the path
     * tail (issue #369).
     *
     * <p>Uses {@code notLikeLeft} rather than {@code notLike(...,"%:")}: the
     * latter auto-wraps the value with extra {@code %} on both sides AND
     * escapes the user-supplied {@code %}, producing a {@code %%:%} pattern
     * that matches <em>any id containing a colon</em> — silently filtering
     * out every {@code webchat:…}, {@code feishu:…}, {@code cron:…}
     * conversation from the list. {@code notLikeLeft} only prepends the
     * wildcard, giving the intended {@code NOT LIKE '%:'} ("does not end
     * with a colon").
     */
    private void applyMalformedIdGuard(LambdaQueryWrapper<ConversationEntity> w) {
        w.notLikeLeft(ConversationEntity::getConversationId, ":");
    }

    /** Keep worker evidence sessions out of ordinary list/page SQL, including legacy rows. */
    private void applyOrdinaryConversationGuard(LambdaQueryWrapper<ConversationEntity> w) {
        w.and(kind -> kind
                        .isNull(ConversationEntity::getConversationKind)
                        .or()
                        .ne(ConversationEntity::getConversationKind, "team_worker"))
                .notLikeRight(ConversationEntity::getConversationId, "team-task-")
                // A deleted parent can leave an empty delegated placeholder behind.
                // Preserve independent access to detached children with actual messages.
                .and(child -> child.notLikeRight(ConversationEntity::getConversationId, "child-")
                        .or().gt(ConversationEntity::getMessageCount, 0));
    }

    /**
     * Whether the user is a global admin (role=admin), resolved from the DB —
     * never from client-controlled data. Gates webchat row visibility in the
     * admin-console list/page: {@link #isConversationOwner} only lets a global
     * admin open a webchat-owned conversation, so only admins should see those
     * rows — otherwise the console lists threads it would then 403 on.
     */
    private boolean isGlobalAdmin(String username) {
        UserEntity u = authService.findByUsername(username);
        return u != null && "admin".equalsIgnoreCase(u.getRole());
    }

    /**
     * Paginated variant used by the Sessions admin page.
     *
     * <p>Mirrors {@link #listConversations(String, Long)}'s filtering (current
     * user rows, top-level only, optional workspace) and adds a
     * {@code keyword} match against title / conversationId. The keyword is
     * case-insensitive and treated as a substring.
     *
     * <p>会话管理页使用的分页查询。在 {@link #listConversations(String, Long)}
     * 的基础上增加 title / conversationId 模糊匹配。
     */
    public com.baomidou.mybatisplus.core.metadata.IPage<ConversationVO> pageConversations(
            String username, Long workspaceId, int page, int size, String keyword) {
        if (page < 1) page = 1;
        if (size < 1 || size > 200) size = 20;

        com.baomidou.mybatisplus.extension.plugins.pagination.Page<ConversationEntity> pager =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(page, size);

        // Admin Sessions page surfaces shared system/channel conversations too,
        // but only to global admins. Non-admins are isolated to their own rows
        // so workspace peers cannot see each other's shared-channel threads (#616).
        LambdaQueryWrapper<ConversationEntity> wrapper = new LambdaQueryWrapper<ConversationEntity>()
                .and(w -> applyOwnerScope(w, username, isGlobalAdmin(username)))
                .and(this::applyMalformedIdGuard)
                .and(this::applyOrdinaryConversationGuard)
                .isNull(ConversationEntity::getParentConversationId)
                .orderByDesc(ConversationEntity::getPinned)
                .orderByDesc(ConversationEntity::getLastActiveTime);
        if (workspaceId != null) {
            wrapper.eq(ConversationEntity::getWorkspaceId, workspaceId);
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            wrapper.and(w -> w
                    .like(ConversationEntity::getTitle, kw)
                    .or()
                    .like(ConversationEntity::getConversationId, kw));
        }

        com.baomidou.mybatisplus.core.metadata.IPage<ConversationEntity> entityPage =
                conversationMapper.selectPage(pager, wrapper);

        List<ConversationEntity> entities = entityPage.getRecords();
        Map<Long, AgentEntity> agentMap;
        if (entities.isEmpty()) {
            agentMap = Map.of();
        } else {
            List<Long> agentIds = entities.stream()
                    .filter(e -> e.getAgentId() != null)
                    .map(ConversationEntity::getAgentId)
                    .distinct()
                    .collect(Collectors.toList());
            agentMap = agentIds.isEmpty()
                    ? Map.of()
                    : agentMapper.selectBatchIds(agentIds).stream()
                            .collect(Collectors.toMap(AgentEntity::getId, a -> a));
        }

        com.baomidou.mybatisplus.core.metadata.IPage<ConversationVO> voPage =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<ConversationVO>(
                        entityPage.getCurrent(), entityPage.getSize(), entityPage.getTotal());
        voPage.setRecords(entities.stream()
                .map(entity -> {
                    AgentEntity agent = entity.getAgentId() != null
                            ? agentMap.get(entity.getAgentId())
                            : null;
                    String agentName = agent != null ? agent.getName() : null;
                    String agentIcon = agent != null ? agent.getIcon() : null;
                    return ConversationVO.from(entity, agentName, agentIcon);
                })
                .collect(Collectors.toList()));
        return voPage;
    }

    /**
     * Get-or-create conversation (backward-compat overload, defaults to workspace 1).
     *
     * <p>获取或创建会话（向后兼容，默认 workspace 1）。
     */
    @Transactional
    public ConversationEntity getOrCreateConversation(String conversationId, Long agentId, String username) {
        return getOrCreateConversation(conversationId, agentId, username, 1L);
    }

    /**
     * Workspace-aware get-or-create.
     *
     * <p>获取或创建会话（workspace 感知）。
     */
    @Transactional
    public ConversationEntity getOrCreateConversation(String conversationId, Long agentId,
                                                       String username, Long workspaceId) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv == null) {
            conv = new ConversationEntity();
            conv.setConversationId(conversationId);
            conv.setAgentId(agentId);
            conv.setUsername(username != null ? username : "anonymous");
            conv.setWorkspaceId(workspaceId != null ? workspaceId : 1L);
            conv.setTitle("新对话");
            conv.setMessageCount(0);
            conv.setLastActiveTime(LocalDateTime.now());
            conversationMapper.insert(conv);
        } else {
            // Defense-in-depth workspace isolation: an existing row whose owning
            // workspace differs from the caller's means two workspaces resolved to
            // the same conversationId. With channel-scoped ids this should no longer
            // happen for channel traffic; refuse rather than silently write the
            // caller's message into another workspace's conversation. Also closes the
            // web-console bare-"default" cross-workspace edge case.
            if (workspaceId != null && conv.getWorkspaceId() != null
                    && !conv.getWorkspaceId().equals(workspaceId)) {
                log.warn("[Conversation] Cross-workspace conversationId collision: id={} owner={} requested={}",
                        conversationId, conv.getWorkspaceId(), workspaceId);
                throw new IllegalArgumentException("会话不属于当前工作区");
            }
            if (!conv.getUsername().equals(username)) {
                throw new IllegalArgumentException("无权操作该会话");
            }
        }
        return conv;
    }

    /**
     * WebChat get-or-create that also records the thread's {@code sessionId} on
     * insert, so the visitor's /sessions listing can recover it even when the
     * conversationId hashes (long visitorId + sessionId). The session id is
     * written only when the row is first created; an existing row is left as-is.
     */
    @Transactional
    public ConversationEntity getOrCreateWebchatConversation(String conversationId, Long agentId,
                                                             String username, Long workspaceId,
                                                             String sessionId) {
        return getOrCreateWebchatConversation(conversationId, agentId, username, workspaceId, sessionId, null);
    }

    /**
     * WebChat get-or-create with an optional caller-supplied title.
     * <p>
     * When the row is freshly inserted and {@code title} is non-blank, it
     * overrides the default {@code "新对话"}; otherwise the default is kept and
     * {@link #saveMessage} will still derive a title from the first user
     * message. An existing row is never rewritten — neither {@code sessionId}
     * nor {@code title} are clobbered, so a session created via
     * {@code POST /sessions} with a caller-supplied title keeps that title
     * when the first {@code /stream} message later lands.
     */
    @Transactional
    public ConversationEntity getOrCreateWebchatConversation(String conversationId, Long agentId,
                                                             String username, Long workspaceId,
                                                             String sessionId, String title) {
        boolean existed = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId)) != null;
        ConversationEntity conv = getOrCreateConversation(conversationId, agentId, username, workspaceId);
        if (!existed) {
            boolean dirty = false;
            if (sessionId != null && !sessionId.isBlank() && conv.getWebchatSessionId() == null) {
                conv.setWebchatSessionId(sessionId);
                dirty = true;
            }
            if (title != null && !title.isBlank()) {
                conv.setTitle(title.trim());
                dirty = true;
            }
            if (dirty) {
                conversationMapper.updateById(conv);
            }
        }
        return conv;
    }

    /**
     * List a webchat visitor's own conversations (top-level threads), ordered
     * pinned-desc then last-active-desc.
     * <p>
     * Scoped to {@code username = owner} only — unlike {@link #listConversations}
     * it does <b>not</b> pull in {@code system} rows, so a visitor's /sessions
     * call doesn't load every IM/cron conversation in the database just to list
     * its own handful of threads. The caller still applies the channel-prefix
     * filter (literal {@code startsWith}, wildcard-safe) to isolate the channel.
     */
    public List<ConversationEntity> listWebchatConversations(String username) {
        return conversationMapper.selectList(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getUsername, username)
                .isNull(ConversationEntity::getParentConversationId)
                .orderByDesc(ConversationEntity::getPinned)
                .orderByDesc(ConversationEntity::getLastActiveTime));
    }

    /**
     * Create a child conversation (delegation scenario), linking it back to
     * its parent via {@code parentConversationId}.
     *
     * <p>创建子会话（委派场景），关联父会话 ID。
     */
    @Transactional
    public ConversationEntity createChildConversation(String childConversationId, Long agentId,
                                                        String username, Long workspaceId,
                                                        String parentConversationId) {
        return createChildConversation(childConversationId, agentId, username, workspaceId,
                parentConversationId, "primary");
    }

    @Transactional
    public ConversationEntity createChildConversation(String childConversationId, Long agentId,
                                                        String username, Long workspaceId,
                                                        String parentConversationId,
                                                        String conversationKind) {
        ConversationEntity conv = getOrCreateConversation(childConversationId, agentId, username, workspaceId);
        conv.setParentConversationId(parentConversationId);
        conv.setConversationKind(conversationKind == null || conversationKind.isBlank()
                ? "primary" : conversationKind);
        conv.setTitle("子任务");
        conversationMapper.updateById(conv);
        return conv;
    }

    /**
     * Get-or-create a shared channel conversation.
     *
     * <p>IM-channel (Feishu / DingTalk / WeCom / …) conversations use the
     * shared {@code system} owner and are only surfaced to global admins in the
     * admin console. For legacy rows whose owner was
     * historically written as a sender nickname / {@code open_id}, this
     * method silently rewrites it to {@code system} on read — otherwise the
     * admin console list and message endpoints would 403 those rows.
     *
     * <p>获取或创建共享渠道会话。IM 渠道（飞书 / 钉钉 / 企微等）的会话统一使用
     * {@code system} 作为 owner，并仅在全局管理员控制台中展示。对于历史上已写成
     * 发送者昵称 / open_id 的会话，这里会自动修正为 {@code system}，避免管理员
     * 控制台列表和消息接口因权限校验而不可见。
     */
    @Transactional
    public ConversationEntity getOrCreateSharedConversation(String conversationId, Long agentId) {
        return getOrCreateSharedConversation(conversationId, agentId, null);
    }

    /**
     * Workspace-aware get-or-create for shared channel conversations.
     *
     * <p>Delegates to the 5-arg overload with {@code null} model defaults —
     * preserves the legacy behavior for any caller that doesn't have an
     * agent-level model to inherit from.
     *
     * <p>获取或创建共享渠道会话（workspace 感知）。委托到 5 参重载，model 默认值传
     * {@code null}，保留对不需要继承 agent 模型的调用方的旧行为。
     */
    @Transactional
    public ConversationEntity getOrCreateSharedConversation(String conversationId, Long agentId, Long workspaceId) {
        return getOrCreateSharedConversation(conversationId, agentId, workspaceId, null, null);
    }

    /**
     * Get-or-create variant that seeds the conversation's pinned model from
     * an agent-level default. Used by the IM channel path
     * ({@code ChannelMessageRouter}) so that new IM conversations inherit
     * the agent's currently-configured model as a baseline.
     *
     * <p><b>Idempotent on the model fields</b>: the {@code defaultModelProvider}
     * / {@code defaultModelName} are written <i>only</i> when the conversation
     * is freshly inserted. For an existing conversation — including one the
     * user already pinned to a different model via the admin UI — the model
     * fields are left untouched. This is the core fix for issue #183: the
     * IM channel call site supplies the agent default, but a user-pinned
     * model wins on every subsequent message.
     *
     * <p>Both defaults must be non-blank to take effect. A half-populated
     * pair (provider without name, or vice versa) is treated as no seed —
     * matches {@link #updateConversationModel} so a malformed agent row
     * doesn't pin an unusable model.
     */
    @Transactional
    public ConversationEntity getOrCreateSharedConversation(String conversationId, Long agentId, Long workspaceId,
                                                            String defaultModelProvider, String defaultModelName) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        boolean seedModel = defaultModelProvider != null && !defaultModelProvider.isBlank()
                && defaultModelName != null && !defaultModelName.isBlank();
        if (conv == null) {
            conv = new ConversationEntity();
            conv.setConversationId(conversationId);
            conv.setAgentId(agentId);
            conv.setUsername(SYSTEM_USER);
            conv.setWorkspaceId(workspaceId != null ? workspaceId : 1L);
            conv.setTitle("新对话");
            conv.setMessageCount(0);
            conv.setLastActiveTime(LocalDateTime.now());
            // Seed the agent-default model so the very first turn picks the
            // right provider. Subsequent admin-UI switches go through
            // updateConversationModel and override this baseline.
            if (seedModel) {
                conv.setModelProvider(defaultModelProvider);
                conv.setModelName(defaultModelName);
            }
            try {
                conversationMapper.insert(conv);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // Concurrent insert: another thread won the race — re-query
                // and fall through to the owner-correction block below.
                // 并发插入：另一个线程已创建，回退到查询；继续走下面的 owner 修正逻辑。
                conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                        .eq(ConversationEntity::getConversationId, conversationId));
                if (conv == null) {
                    throw new IllegalStateException("Conversation vanished after duplicate key: " + conversationId, e);
                }
            }
        }

        boolean changed = false;
        if (!SYSTEM_USER.equals(conv.getUsername())) {
            conv.setUsername(SYSTEM_USER);
            changed = true;
        }
        // Shared conversations (IM channel sessions, cron job-specific rows)
        // take their agent from the caller's current authoritative binding —
        // the channel's bound agent for IM, the job's bound agent for cron.
        // Sync so the admin sidebar / dashboard / context resolution all see
        // the same agent the runtime is dispatching to; otherwise an admin
        // who rebinds a channel from A to B leaves every existing
        // conversation pointing at the old A.
        //
        // Exception: Web-origin cron uses {@code tasks_<workspaceId>} as a
        // single aggregate conversation for ALL of the workspace's web cron
        // runs (see CronConversationResolver). Many jobs with different
        // bound agents land in that same row; overwriting agentId per run
        // would make the header / avatar / model selector flicker to
        // whichever cron fired last. The aggregate has no single "owner
        // agent" — leave its agentId alone (the original first-runner value
        // is fine; UI treats this conversation specially anyway).
        boolean isCronAggregate = conversationId != null && conversationId.startsWith("tasks_");
        if (!isCronAggregate && agentId != null && !agentId.equals(conv.getAgentId())) {
            conv.setAgentId(agentId);
            changed = true;
        }
        // Backfill model on an already-existing conversation only when BOTH
        // model fields are still null. Pinning is sticky once set: if the
        // user (or an earlier turn) wrote either column, we don't touch it.
        // This handles legacy IM conversations created before this fix
        // landed — they get the agent default on next inbound message and
        // remain pinned thereafter.
        if (seedModel
                && (conv.getModelProvider() == null || conv.getModelProvider().isBlank())
                && (conv.getModelName() == null || conv.getModelName().isBlank())) {
            conv.setModelProvider(defaultModelProvider);
            conv.setModelName(defaultModelName);
            changed = true;
        }
        if (changed) {
            conversationMapper.updateById(conv);
        }
        return conv;
    }

    /**
     * Persist a message and update the conversation's aggregate counters
     * ({@code messageCount}, {@code lastActiveTime}, {@code lastMessage}).
     *
     * <p>保存消息并更新会话统计。
     */
    @Transactional
    public MessageEntity saveMessage(String conversationId, String role, String content) {
        return saveMessage(conversationId, role, content, null, "completed");
    }

    @Transactional
    public MessageEntity saveMessage(String conversationId, String role, String content, List<MessageContentPart> parts) {
        return saveMessage(conversationId, role, content, parts, "completed");
    }

    @Transactional
    public MessageEntity saveMessage(String conversationId, String role, String content,
            List<MessageContentPart> parts, String status) {
        return saveMessage(conversationId, role, content, parts, status, 0, 0, null, null);
    }

    @Transactional
    public MessageEntity saveMessage(String conversationId, String role, String content,
            List<MessageContentPart> parts, String status,
            int promptTokens, int completionTokens,
            String runtimeModel, String runtimeProvider) {
        return saveMessage(conversationId, role, content, parts, status,
                promptTokens, completionTokens, runtimeModel, runtimeProvider, null);
    }

    @Transactional
    public MessageEntity saveMessage(String conversationId, String role, String content,
            List<MessageContentPart> parts, String status,
            int promptTokens, int completionTokens,
            String runtimeModel, String runtimeProvider, String metadata) {
        return saveMessage(conversationId, role, content, parts, status,
                promptTokens, completionTokens, 0, 0, 0, runtimeModel, runtimeProvider, metadata);
    }

    @Transactional
    public MessageEntity saveMessage(String conversationId, String role, String content,
            List<MessageContentPart> parts, String status,
            int promptTokens, int completionTokens,
            int cacheReadTokens, int cacheWriteTokens, int reasoningTokens,
            String runtimeModel, String runtimeProvider, String metadata) {
        MessageEntity message = new MessageEntity();
        message.setConversationId(conversationId);
        message.setRole(role);
        message.setContent(content);
        message.setContentParts(serializeParts(parts));
        message.setStatus(status != null ? status : "completed");
        message.setTokenUsage(promptTokens + completionTokens);
        message.setPromptTokens(promptTokens);
        message.setCompletionTokens(completionTokens);
        message.setCacheReadTokens(cacheReadTokens);
        message.setCacheWriteTokens(cacheWriteTokens);
        message.setReasoningTokens(reasoningTokens);
        message.setRuntimeModel(runtimeModel);
        message.setRuntimeProvider(runtimeProvider);
        message.setMetadata(metadata != null ? metadata : "{}");  // Initialize as empty JSON object / 初始化为空对象
        messageMapper.insert(message);

        // Update aggregate counters on the parent conversation row.
        // 更新会话信息（消息计数、最后活跃时间、最后一条摘要）。
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setMessageCount(conv.getMessageCount() + 1);
            conv.setLastActiveTime(LocalDateTime.now());
            String summary = summarizeMessage(content, parts);
            // Derive the conversation title from the first user message
            // (only when the title is still the default "新对话").
            // Internal orchestration notes (e.g. team task settlement rows,
            // metadata type team_announce) are user-role for context-pipeline
            // reasons but must never become the visible conversation title.
            // 用第一条用户消息作为会话标题。
            if ("user".equals(role) && "新对话".equals(conv.getTitle())
                    && (metadata == null || !metadata.contains("\"team_announce\""))) {
                conv.setTitle(summary.length() > 20 ? summary.substring(0, 20) + "..." : summary);
            }
            // Keep a short preview of the latest assistant reply for the
            // sidebar / list view (last_message column).
            // 保存最后一条 AI 回复摘要。
            if ("assistant".equals(role)) {
                conv.setLastMessage(summary.length() > 50 ? summary.substring(0, 50) + "..." : summary);
            }
            conversationMapper.updateById(conv);
        }
        return message;
    }

    /**
     * Update a message's metadata JSON (toolCalls, plan, currentPhase, …).
     *
     * <p>更新消息的元数据（toolCalls / plan / currentPhase 等）。
     */
    @Transactional
    public void updateMessageMetadata(Long messageId, String metadata) {
        MessageEntity message = new MessageEntity();
        message.setId(messageId);
        message.setMetadata(metadata);
        messageMapper.updateById(message);
    }

    /**
     * Rename a conversation.
     *
     * <p>重命名会话。
     */
    @Transactional
    public void renameConversation(String conversationId, String title) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setTitle(title);
            conversationMapper.updateById(conv);
        }
    }

    /**
     * Pin or unpin a conversation. Pinned conversations sort ahead of unpinned
     * ones in the sidebar list regardless of last-active time.
     */
    public void setPinned(String conversationId, boolean pinned) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setPinned(pinned ? 1 : 0);
            conversationMapper.updateById(conv);
        }
    }

    /**
     * Archive or unarchive a conversation (webchat soft-close). Mirrors
     * {@link #setPinned}: archived threads stay on disk (history preserved,
     * addressable, downloadable) but are excluded from default listings; the
     * caller opts back in via {@code includeArchived=true}.
     */
    public void setArchived(String conversationId, boolean archived) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setArchived(archived ? 1 : 0);
            conversationMapper.updateById(conv);
        }
    }

    /**
     * Update a conversation's stream status ({@code running} / {@code idle}).
     *
     * <p>更新会话的流状态（running / idle）。
     */
    @Transactional
    public void updateStreamStatus(String conversationId, String streamStatus) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setStreamStatus(streamStatus);
            conversationMapper.updateById(conv);
        }
    }

    /**
     * Pin the model a conversation uses. A blank provider or model id is a
     * no-op (no override supplied — the conversation keeps inheriting the
     * agent / global default). The write is skipped when the stored value
     * already matches, so persisting the same model on every turn costs only
     * a SELECT.
     */
    @Transactional
    public void updateConversationModel(String conversationId, String modelProvider, String modelName) {
        if (modelProvider == null || modelProvider.isBlank()
                || modelName == null || modelName.isBlank()) {
            return;
        }
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv == null) {
            return;
        }
        if (modelProvider.equals(conv.getModelProvider()) && modelName.equals(conv.getModelName())) {
            return;
        }
        conv.setModelProvider(modelProvider);
        conv.setModelName(modelName);
        conversationMapper.updateById(conv);
    }

    /**
     * Clear a conversation's pinned model so it falls back to the agent /
     * global default. Counterpart of {@link #updateConversationModel}, which
     * deliberately treats blank input as "no override supplied" — resetting
     * therefore needs its own explicit entry point. The null-write goes
     * through an update wrapper because {@code updateById} skips null fields.
     */
    @Transactional
    public void clearConversationModel(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        conversationMapper.update(null, new LambdaUpdateWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId)
                .set(ConversationEntity::getModelProvider, null)
                .set(ConversationEntity::getModelName, null));
    }

    /**
     * Persist an assistant placeholder marker only when the last message is a
     * user turn (i.e., the assistant never got to reply). Used by the admin
     * force-recycle path so a torn-down turn leaves a visible "已被用户中止"
     * marker instead of an empty conversation. Idempotent: if the previous
     * emergency-save path already wrote an assistant row, this is a no-op.
     *
     * @return the saved message, or {@code null} if the marker was not needed
     */
    @Transactional
    public MessageEntity saveStopMarkerIfDangling(String conversationId, String markerText, String status) {
        List<MessageEntity> recent = messageMapper.selectList(
                new LambdaQueryWrapper<MessageEntity>()
                        .eq(MessageEntity::getConversationId, conversationId)
                        .orderByDesc(MessageEntity::getCreateTime)
                        .orderByDesc(MessageEntity::getId)
                        .last("LIMIT 1"));
        if (recent.isEmpty()) return null;
        MessageEntity last = recent.get(0);
        if (!"user".equals(last.getRole())) return null;
        return saveMessage(conversationId, "assistant", markerText, null,
                status != null ? status : "stopped");
    }

    /**
     * Get the latest message preview text for a conversation — used by
     * rate-limit guards and similar duplicate-detection paths.
     *
     * <p>获取会话最后一条消息内容（用于 rate limit 防护等场景）。
     */
    public String getLastMessage(String conversationId) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        return conv != null ? conv.getLastMessage() : null;
    }

    /**
     * Post-rewind snapshot handed back to the controller so the UI can sync
     * the sidebar (message count + preview) without a follow-up query.
     */
    public record RewindResult(int deletedCount, int messageCount, String lastMessage) {
    }

    /**
     * Delete the given message and every message after it (compression
     * boundary rows included), returning the conversation to the state just
     * before that message. Aggregate counters ({@code messageCount},
     * {@code lastMessage}, {@code lastActiveTime}) are recomputed from the
     * surviving rows.
     *
     * <p>回退到指定消息：删除该消息及其之后的所有消息，并重算会话统计。
     *
     * @return snapshot of the post-rewind state, or {@code null} when the
     *         message does not belong to the conversation
     */
    @Transactional
    public RewindResult rewindToMessage(String conversationId, Long messageId) {
        List<MessageEntity> all = listMessages(conversationId);
        int index = -1;
        for (int i = 0; i < all.size(); i++) {
            if (messageId.equals(all.get(i).getId())) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return null;
        }
        List<Long> doomedIds = all.subList(index, all.size()).stream()
                .map(MessageEntity::getId)
                .toList();
        messageMapper.delete(new LambdaQueryWrapper<MessageEntity>()
                .eq(MessageEntity::getConversationId, conversationId)
                .in(MessageEntity::getId, doomedIds));

        List<MessageEntity> remaining = all.subList(0, index);
        String lastMessage = remaining.stream()
                .filter(m -> "assistant".equals(m.getRole()))
                .reduce((first, second) -> second)
                .map(this::assistantPreview)
                .orElse(null);
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setMessageCount(remaining.size());
            conv.setLastMessage(lastMessage);
            conv.setLastActiveTime(LocalDateTime.now());
            conversationMapper.updateById(conv);
        }
        log.info("[Conversation] Rewound conv={} to before message {}, deleted {} rows",
                conversationId, messageId, doomedIds.size());
        return new RewindResult(doomedIds.size(), remaining.size(), lastMessage);
    }

    /**
     * Seed for a regenerate turn: the persisted user message whose reply is
     * being regenerated. {@code parts} are already deserialized so the caller
     * can rebuild the prompt exactly as the original turn saw it.
     */
    public record RegenerateSeed(Long seedMessageId, String content, List<MessageContentPart> parts) {
    }

    /**
     * Prepare a regenerate turn: locate the most recent user message, delete
     * every row after it (the assistant reply block, including any trailing
     * system/boundary rows), and return that user message as the new turn's
     * input. The caller re-runs the agent WITHOUT persisting a new user row,
     * so {@code mate_message} stays free of duplicates.
     *
     * <p>When the user message is already the conversation tail (the reply
     * never got persisted — stream died mid-turn), nothing is deleted and the
     * seed is still returned, which doubles as the recovery path.
     *
     * <p>准备重新生成：删除最近一条 user 消息之后的所有行并返回该消息作为种子。
     *
     * @return the seed, or {@code null} when the conversation has no user
     *         message to regenerate from
     */
    @Transactional
    public RegenerateSeed prepareRegenerate(String conversationId) {
        return prepareRegenerate(conversationId, null);
    }

    /** Reject reattribution before deleting any persisted assistant history. */
    @Transactional
    public RegenerateSeed prepareRegenerate(String conversationId, String expectedOwner) {
        List<MessageEntity> all = listMessages(conversationId);
        int i = all.size() - 1;
        while (i >= 0 && !"user".equals(all.get(i).getRole())) {
            i--;
        }
        if (i < 0) {
            return null;
        }
        MessageEntity seed = all.get(i);
        if (expectedOwner != null && !expectedOwner.equals(MessageMetadataJson.textValue(
                seed.getMetadata(), MemoryOwnerResolver.MESSAGE_OWNER_KEY))) {
            throw new IllegalArgumentException("Cannot regenerate a turn with a different or unknown memory owner");
        }
        if (i + 1 < all.size()) {
            rewindToMessage(conversationId, all.get(i + 1).getId());
        }
        return new RegenerateSeed(seed.getId(), seed.getContent(), parseMessageParts(seed));
    }

    /**
     * Sidebar preview of an assistant reply — same summarization and 50-char
     * truncation that {@link #saveMessage} applies to the
     * {@code last_message} column.
     */
    private String assistantPreview(MessageEntity message) {
        String summary = summarizeMessage(message.getContent(), parseMessageParts(message));
        return summary.length() > 50 ? summary.substring(0, 50) + "..." : summary;
    }

    /**
     * Get a conversation's message count.
     *
     * <p>获取会话的消息数量。
     */
    public int getMessageCount(String conversationId) {
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        return conv != null && conv.getMessageCount() != null ? conv.getMessageCount() : 0;
    }

    /**
     * Load the full message history for a conversation in chronological order.
     *
     * <p>获取会话的消息历史。
     */
    public List<MessageEntity> listMessages(String conversationId) {
        return messageMapper.selectList(new LambdaQueryWrapper<MessageEntity>()
                .eq(MessageEntity::getConversationId, conversationId)
                .orderByAsc(MessageEntity::getCreateTime)
                .orderByAsc(MessageEntity::getId));
    }

    /**
     * Returns the most recent compression boundary row for the conversation,
     * or {@code null} if no boundary exists yet. Used by the agent loader to
     * recover the structured summary when the boundary itself sits outside the
     * recent-message window — without this, a long conversation that already
     * compacted would feed the model the last N raw messages while silently
     * dropping the goal / progress digest the boundary holds.
     *
     * <p>Implemented as a single indexed query rather than a full
     * {@code listMessages} + filter so it stays cheap on conversations with
     * thousands of messages. Selection: {@code role=system} +
     * {@code metadata like '%compression_summary%'} (the metadata column always
     * carries that literal — see {@link #saveCompressionSummary}).
     */
    public MessageEntity findLatestCompressionBoundary(String conversationId) {
        return messageMapper.selectOne(new LambdaQueryWrapper<MessageEntity>()
                .eq(MessageEntity::getConversationId, conversationId)
                .eq(MessageEntity::getRole, "system")
                .like(MessageEntity::getMetadata, "compression_summary")
                .orderByDesc(MessageEntity::getCreateTime)
                .orderByDesc(MessageEntity::getId)
                .last("LIMIT 1"));
    }

    /**
     * Load the most recent N messages — pulled DESC then reversed to ASC.
     * Uses the composite index {@code (conversation_id, create_time)} for
     * efficient tail pagination.
     *
     * <p>加载最近 N 条消息（倒序取出后翻转为正序）；利用复合索引
     * {@code (conversation_id, create_time)} 高效分页。
     */
    public List<MessageEntity> listRecentMessages(String conversationId, int lastN) {
        List<MessageEntity> recent = messageMapper.selectList(
                new LambdaQueryWrapper<MessageEntity>()
                        .eq(MessageEntity::getConversationId, conversationId)
                        .orderByDesc(MessageEntity::getCreateTime)
                        .orderByDesc(MessageEntity::getId)
                        .last("LIMIT " + lastN));
        Collections.reverse(recent);
        return recent;
    }

    /**
     * Load a page of messages older than a given id — used by the frontend
     * pull-up infinite-scroll. Results are returned DESC; the caller is
     * responsible for reversing if it needs ASC.
     *
     * <p>分页加载指定 ID 之前的消息（用于前端上拉加载更早消息）；
     * 返回倒序结果，调用方需自行 reverse。
     */
    public List<MessageEntity> listMessagesBefore(String conversationId, Long beforeId, int limit) {
        List<MessageEntity> results = messageMapper.selectList(
                new LambdaQueryWrapper<MessageEntity>()
                        .eq(MessageEntity::getConversationId, conversationId)
                        .lt(MessageEntity::getId, beforeId)
                        .orderByDesc(MessageEntity::getCreateTime)
                        .orderByDesc(MessageEntity::getId)
                        .last("LIMIT " + limit));
        Collections.reverse(results);
        return results;
    }

    /**
     * Count the total number of messages in a conversation.
     *
     * <p>查询会话消息总数。
     */
    public long countMessages(String conversationId) {
        return messageMapper.selectCount(
                new LambdaQueryWrapper<MessageEntity>()
                        .eq(MessageEntity::getConversationId, conversationId));
    }

    /**
     * Persist a compaction boundary as a role=system message. The body is
     * the summary text; the metadata describes <em>what happened</em> at
     * this boundary (trigger, pre/post tokens, how many messages were
     * summarised, how many spill files were produced, how many tail
     * messages survived). On the next load this row is the cut-off — older
     * messages are skipped, the model picks up from the summary forward.
     *
     * <p>Backward-compat overload: legacy callers that only know the row
     * count still work and produce a minimal metadata block.
     */
    public void saveCompressionSummary(String conversationId, String summary, int compressedCount) {
        saveCompressionSummary(conversationId, summary, compressedCount, Map.of());
    }

    /**
     * Same as {@link #saveCompressionSummary(String, String, int, Map)} but
     * returns the inserted row's id so callers (notably
     * {@code ConversationWindowManager}) can include the {@code summaryId}
     * in the {@code compact_status} SSE payload. The id is also written back
     * into the row's metadata JSON by the underlying overload, so the row is
     * still self-describing if a client misses the SSE event and loads
     * history later.
     *
     * <p>Returns {@code null} when the insert path failed (logged at INFO);
     * callers should treat that as "no boundary was persisted" and still
     * broadcast a {@code done} event without {@code summaryId}.
     */
    public Long saveCompressionSummaryReturningId(String conversationId, String summary,
                                                  int compressedCount, Map<String, Object> extraMetadata) {
        return saveCompressionSummaryInternal(conversationId, summary, compressedCount, extraMetadata);
    }

    /**
     * Same as the 3-arg overload but accepts extra structured fields that
     * are merged into the boundary's metadata JSON. Fields the frontend
     * and observability pipeline care about:
     * <ul>
     *   <li>{@code trigger} — what fired this boundary
     *       ({@code token_threshold}, {@code user_compact}, etc.)</li>
     *   <li>{@code preTokens} / {@code postTokens} — context size before
     *       and after, for the in-prompt status row</li>
     *   <li>{@code messagesSummarized} / {@code tailKept} — partition
     *       counts the user sees in the boundary card</li>
     *   <li>{@code toolResultsSpilled} — how many bodies the spill store
     *       absorbed during this boundary</li>
     *   <li>{@code summaryId} — stable id (the inserted message id) for
     *       deep-linking from the SSE event</li>
     * </ul>
     * <p>{@code type=compression_summary} is always present — the loader
     * keys off it. {@code compressedCount} is kept for backward compat.
     */
    public void saveCompressionSummary(String conversationId, String summary, int compressedCount,
                                       Map<String, Object> extraMetadata) {
        saveCompressionSummaryInternal(conversationId, summary, compressedCount, extraMetadata);
    }

    private Long saveCompressionSummaryInternal(String conversationId, String summary, int compressedCount,
                                                Map<String, Object> extraMetadata) {
        MessageEntity entity = new MessageEntity();
        entity.setConversationId(conversationId);
        entity.setRole("system");
        entity.setContent(summary);
        entity.setStatus("completed");

        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("type", "compression_summary");
        metadata.put("compressedCount", compressedCount);
        if (extraMetadata != null) {
            extraMetadata.forEach((k, v) -> {
                if (v != null) metadata.put(k, v);
            });
        }
        // First write a placeholder so the row lands with the structured
        // fields; we backfill summaryId in a second step once MyBatis Plus
        // has assigned the snowflake id. ASSIGN_ID actually populates the
        // id BEFORE flushing the INSERT, but reading it back this way means
        // the contract holds even if the ID generation strategy changes.
        try {
            entity.setMetadata(objectMapper.writeValueAsString(metadata));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("[Conversation] Failed to serialise compaction metadata, falling back to minimal: {}",
                    e.getMessage());
            entity.setMetadata("{\"type\":\"compression_summary\",\"compressedCount\":" + compressedCount + "}");
        }
        messageMapper.insert(entity);

        // Backfill summaryId now that the row owns an id. Best-effort: a
        // failure here doesn't invalidate the boundary itself, it just
        // means SSE clients won't have a deep-link target for this row.
        if (entity.getId() != null) {
            metadata.put("summaryId", entity.getId());
            try {
                entity.setMetadata(objectMapper.writeValueAsString(metadata));
                messageMapper.updateById(entity);
            } catch (Exception e) {
                log.warn("[Conversation] Failed to backfill summaryId on compression boundary: {}",
                        e.getMessage());
            }
        }
        log.info("[Conversation] Saved compression boundary conv={}, compressedCount={}, metadata={}",
                conversationId, compressedCount, entity.getMetadata());
        return entity.getId();
    }

    public List<MessageVO> listMessageViews(String conversationId) {
        return listMessages(conversationId).stream()
                .map(message -> MessageVO.from(message, parseMessageParts(message), renderMessageContent(message)))
                .toList();
    }

    /**
     * Render the whole conversation as one linear transcript for debugging and
     * acceptance: every reasoning span, tool call, tool result and answer in
     * emission order. Server paths (never the file system) are exposed, same as
     * {@link #renderMessageContent(MessageEntity, boolean)} with
     * {@code includePath=false}.
     */
    public String renderTrajectory(String conversationId) {
        List<MessageEntity> messages = listMessages(conversationId);
        List<String> rendered = messages.stream()
                .map(message -> renderMessageContent(message, false))
                .toList();
        return new TrajectoryRenderer(objectMapper).render(conversationId, messages, rendered);
    }

    /**
     * External-facing message views for untrusted callers (webchat visitors).
     * Strips the server-side absolute file path from both the structured parts
     * ({@code path} nulled) and the rendered text, so the server filesystem
     * layout is never disclosed. Visitors still get {@code fileUrl} / {@code
     * fileName} / {@code contentType} to render and download attachments.
     */
    public List<MessageVO> listMessageViewsExternal(String conversationId) {
        return toExternalMessageViews(listMessages(conversationId));
    }

    /**
     * Map already-loaded message entities to external (path-stripped) views.
     * Shared by the full-list and paginated webchat paths so sanitization stays
     * in one place.
     */
    public List<MessageVO> toExternalMessageViews(List<MessageEntity> messages) {
        return messages.stream()
                .map(message -> {
                    List<MessageContentPart> parts = parseMessageParts(message);
                    parts.forEach(p -> {
                        if (p != null) {
                            p.setPath(null);
                        }
                    });
                    return MessageVO.from(message, parts, renderMessageContent(message, false));
                })
                .toList();
    }

    /**
     * Delete a conversation and cascade-clean every row that referenced it.
     * <p>
     * Tables cleaned in the same transaction:
     * <ul>
     *   <li>{@code mate_message} — chat history</li>
     *   <li>{@code mate_tool_approval} — pending approvals would otherwise
     *       point to a non-existent conversation and surface as ghost items
     *       in the approvals list</li>
     *   <li>{@code mate_async_task} — long-running task records keyed on
     *       this conversation</li>
     *   <li>{@code mate_channel_session} — channel-side session row (the
     *       column is UNIQUE; leaving it would block reuse of the same id)</li>
     *   <li>{@code mate_conversation} — the conversation itself</li>
     * </ul>
     * Child conversations (delegated turns) have their
     * {@code parent_conversation_id} set to NULL rather than cascade-deleted,
     * so the user keeps independent access to delegated work.
     * <p>
     * Audit / history tables ({@code mate_tool_guard_audit_log},
     * {@code mate_cron_job_run}, {@code mate_skill.source_conversation_id},
     * {@code mate_skill_usage_stat}) are intentionally left alone — those
     * are append-only records that should outlive their source conversation.
     * <p>
     * Attachment file cleanup is registered as an after-commit hook so it
     * runs only when the DB cascade actually persists, and an IO failure
     * cannot roll back the database deletes.
     */
    @Transactional
    public void deleteConversation(String conversationId) {
        int messages = messageMapper.delete(new LambdaQueryWrapper<MessageEntity>()
                .eq(MessageEntity::getConversationId, conversationId));
        int approvals = toolApprovalMapper.delete(new LambdaQueryWrapper<ToolApprovalEntity>()
                .eq(ToolApprovalEntity::getConversationId, conversationId));
        int asyncTasks = asyncTaskMapper.delete(new LambdaQueryWrapper<AsyncTaskEntity>()
                .eq(AsyncTaskEntity::getConversationId, conversationId));
        int channelSessions = channelSessionMapper.delete(new LambdaQueryWrapper<ChannelSessionEntity>()
                .eq(ChannelSessionEntity::getConversationId, conversationId));
        int childrenUnlinked = conversationMapper.update(null, new LambdaUpdateWrapper<ConversationEntity>()
                .set(ConversationEntity::getParentConversationId, null)
                .eq(ConversationEntity::getParentConversationId, conversationId));
        int conversations = conversationMapper.delete(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));

        log.info("[Conversation] Deleted {}: messages={}, approvals={}, asyncTasks={},"
                        + " channelSessions={}, childrenUnlinked={}, conversationRow={}",
                conversationId, messages, approvals, asyncTasks,
                channelSessions, childrenUnlinked, conversations);

        registerPostCommitCleanup(conversationId);
    }

    /**
     * After-commit cleanup: file IO and the {@link ConversationDeletedEvent}
     * fan-out both run only if the cascade actually persists, and an IO
     * failure cannot roll back the DB cascade. The event lets approval and
     * async-task modules drop their in-memory state (pendingMap, active
     * pollers, canceled-conv set) so workers cannot resurrect orphan rows
     * after the conversation row is gone.
     */
    private void registerPostCommitCleanup(String conversationId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cleanAttachmentFiles(conversationId);
                    purgeToolResultSpill(conversationId);
                    eventPublisher.publishEvent(new ConversationDeletedEvent(conversationId));
                }
            });
        } else {
            cleanAttachmentFiles(conversationId);
            purgeToolResultSpill(conversationId);
            eventPublisher.publishEvent(new ConversationDeletedEvent(conversationId));
        }
    }

    /**
     * Best-effort: ask the spill store to delete every tool-result file this
     * conversation produced. No-op when no spill store is wired in (legacy
     * deployments or tests that don't need spill). Failures are logged but
     * never propagated — leaving an extra file on disk is a small price
     * compared to surfacing IO errors as a 500 on the delete endpoint.
     */
    private void purgeToolResultSpill(String conversationId) {
        if (toolResultStorage == null) return;
        try {
            toolResultStorage.purgeConversation(conversationId);
        } catch (Exception e) {
            log.warn("[Conversation] tool-result spill purge failed for {}: {}",
                    conversationId, e.getMessage());
        }
    }

    /**
     * Wipe all messages in a conversation and reset its aggregate counters,
     * also cleaning any attachment files those messages produced.
     *
     * <p>清空会话消息（同时清理附件文件）。
     */
    @Transactional
    public void clearMessages(String conversationId) {
        messageMapper.delete(new LambdaQueryWrapper<MessageEntity>()
                .eq(MessageEntity::getConversationId, conversationId));
        ConversationEntity conv = conversationMapper.selectOne(new LambdaQueryWrapper<ConversationEntity>()
                .eq(ConversationEntity::getConversationId, conversationId));
        if (conv != null) {
            conv.setMessageCount(0);
            conv.setLastMessage(null);
            conversationMapper.updateById(conv);
        }
        cleanAttachmentFiles(conversationId);
    }

    public List<MessageContentPart> parseMessageParts(MessageEntity message) {
        if (message == null || message.getContentParts() == null || message.getContentParts().isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(message.getContentParts(), new TypeReference<List<MessageContentPart>>() {});
        } catch (Exception e) {
            log.warn("Failed to parse content_parts for message {}: {}", message.getId(), e.getMessage());
            return List.of(MessageContentPart.parseError(
                    message.getId() != null ? message.getId().toString() : "unknown",
                    e.getMessage() != null ? e.getMessage() : "unknown error"));
        }
    }

    public String renderMessageContent(MessageEntity message) {
        return renderMessageContent(message, true);
    }

    /**
     * Render variant whose {@code includePath} controls whether the server-side
     * file path is embedded in the text. Internal/LLM rendering keeps it (tools
     * resolve files by path); external rendering (webchat visitors) drops it so
     * the server filesystem layout is not disclosed to untrusted callers.
     */
    public String renderMessageContent(MessageEntity message, boolean includePath) {
        List<MessageContentPart> parts = parseMessageParts(message);
        if (parts.isEmpty()) {
            return message.getContent() != null ? message.getContent() : "";
        }

        StringBuilder text = new StringBuilder();
        for (MessageContentPart part : parts) {
            if (part == null || part.getType() == null) {
                continue;
            }
            switch (part.getType()) {
                case "text" -> appendSegment(text, part.getText());
                case "thinking", "tool_call", "parse_error" -> { /* skip — frontend reads these from contentParts directly */ }
                case "file" -> appendSegment(text, renderFilePart(part, includePath));
                case "image", "video", "audio", "model3d" -> appendSegment(text, renderMediaPart(part, includePath));
                default -> appendSegment(text, part.getText());
            }
        }
        return text.toString().trim();
    }

    private String serializeParts(List<MessageContentPart> parts) {
        if (parts == null || parts.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(parts);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize message parts", e);
        }
    }

    private String summarizeMessage(String content, List<MessageContentPart> parts) {
        String rendered = content;
        if ((rendered == null || rendered.isBlank()) && parts != null && !parts.isEmpty()) {
            rendered = parts.stream()
                    .map(part -> {
                        if (part == null || part.getType() == null) {
                            return "";
                        }
                        return switch (part.getType()) {
                            case "text", "thinking" -> safe(part.getText());
                            case "tool_call" -> "";
                            case "file" -> "[附件] " + safe(part.getFileName());
                            default -> safe(part.getText());
                        };
                    })
                    .filter(text -> !text.isBlank())
                    .collect(Collectors.joining(" "));
        }
        if (rendered == null || rendered.isBlank()) {
            return "新消息";
        }
        return rendered;
    }

    /**
     * Render a "file" content part for the LLM prompt. The original filename can be
     * non-ASCII (Chinese, emoji, …); the upload pipeline sanitizes those characters
     * to underscores when storing on disk, so the LLM-visible name and the on-disk
     * name diverge. Surface the actual server-side path here so any tool the LLM
     * picks (read_file / extract_document_text / detect_file_type / …) can be called
     * with a path that resolves directly, instead of relying on per-tool fallbacks.
     */
    private String renderFilePart(MessageContentPart part, boolean includePath) {
        String name = safe(part.getFileName());
        String path = safe(part.getPath());
        if (!includePath || path.isBlank()) {
            return "[附件] " + name;
        }
        return "[附件] " + name + "（路径: " + path + "）";
    }

    /**
     * Render an image/video/audio/3D-model content part for the LLM prompt.
     * <p>
     * Without this marker, media parts are invisible in the rendered text — the LLM
     * sees only the user's accompanying text and has no idea an attachment was sent.
     * That fails closed when the multimodal Media injection in {@code BaseAgent} is
     * upstream-stripped (model heuristic claims vision but the actual provider drops
     * the image), leaving the agent to ask "which image?" for an attachment the user
     * already uploaded. The path lets file-reading tools ({@code read_file},
     * {@code extract_document_text}, {@code detect_file_type}) work as a fallback.
     */
    private String renderMediaPart(MessageContentPart part, boolean includePath) {
        String label = switch (part.getType()) {
            case "image" -> "[图片]";
            case "video" -> "[视频]";
            case "audio" -> "[音频]";
            case "model3d" -> "[3D 模型]";
            default -> "[附件]";
        };
        String name = safe(part.getFileName());
        if (name.isBlank()) {
            name = "未命名";
        }
        String path = safe(part.getPath());
        StringBuilder rendered = new StringBuilder(label).append(' ').append(name);
        if (includePath && !path.isBlank()) {
            rendered.append("（路径: ").append(path).append("）");
        }
        // A persisted caption (vision sidecar output) carries the image content
        // into later turns: history user messages replay as text only, so without
        // this the model would lose all knowledge of the attachment after turn 1.
        String caption = safe(part.getCaption());
        if (!caption.isBlank()) {
            rendered.append("\n[图片内容] ").append(caption.trim());
        }
        return rendered.toString();
    }

    /**
     * Overwrite a message's {@code content_parts} with an updated list — used by
     * the vision sidecar to persist generated captions back onto image parts so
     * later turns retain the image description (history replay is text-only).
     * Best-effort: a serialization or DB failure is logged, not propagated, so
     * the in-flight chat turn is never broken by a caption write.
     */
    public void updateMessageParts(MessageEntity message, List<MessageContentPart> parts) {
        if (message == null || message.getId() == null || parts == null || parts.isEmpty()) {
            return;
        }
        try {
            message.setContentParts(serializeParts(parts));
            messageMapper.updateById(message);
        } catch (Exception e) {
            log.warn("Failed to persist updated content_parts for message {}: {}",
                    message.getId(), e.getMessage());
        }
    }

    private void appendSegment(StringBuilder builder, String text) {
        String safeText = safe(text);
        if (safeText.isBlank()) {
            return;
        }
        if (!builder.isEmpty()) {
            builder.append('\n');
        }
        builder.append(safeText);
    }

    private String safe(String text) {
        return text == null ? "" : text;
    }

    /**
     * Remove all approval-placeholder assistant messages from a conversation.
     *
     * <p>Called before replay so the LLM context contains no approval-related
     * stub text that could confuse the next turn.
     *
     * <p>删除指定会话中所有审批占位 assistant 消息。在 replay 前调用，
     * 确保 LLM 上下文中不包含任何审批相关文本。
     */
    /**
     * Reconcile persisted assistant-message state when one or more pending approvals
     * leave the {@code pending} status (approve / deny / timeout / superseded / consumed).
     * <p>
     * For each assistant message in the conversation whose
     * {@code metadata.pendingApproval.pendingId} appears in {@code resolvedPendingIds}
     * and whose {@code metadata.pendingApproval.status == "pending_approval"}, this
     * method updates three fields atomically (within a single transaction):
     * <ol>
     *   <li>{@code metadata.pendingApproval.status} → {@code decision.pendingApprovalStatus}</li>
     *   <li>{@code metadata.currentPhase} flips {@code awaiting_approval} → {@code resolved}</li>
     *   <li>{@code MessageEntity.status} flips {@code awaiting_approval}
     *       → {@code decision.messageStatus} (one of the existing terminal states the
     *       frontend Message.status union supports)</li>
     * </ol>
     * Without this synchronization, a page refresh re-hydrates the stale
     * {@code pending_approval} status from message metadata and the UI pops a ghost
     * approval banner for an approval the user already settled. See RFC-067 §4.1.5.
     * <p>
     * Idempotent: messages whose metadata does not match, or whose status already moved
     * off {@code pending_approval}, are left untouched. Timeout / superseded callers
     * pass {@link MetadataDecision#DENIED}; the more specific terminal status lives
     * on {@code mate_tool_approval.status} for audit (see RFC-067 §4.4.1).
     *
     * @param conversationId target conversation
     * @param resolvedPendingIds pendingIds whose owning message metadata should be reconciled
     * @param decision the metadata-layer decision to apply
     * @return number of messages whose state was rewritten
     */
    @Transactional
    public int markPendingApprovalsResolved(String conversationId,
                                            java.util.Set<String> resolvedPendingIds,
                                            MetadataDecision decision) {
        if (conversationId == null || resolvedPendingIds == null || resolvedPendingIds.isEmpty()) {
            return 0;
        }
        if (decision == null) {
            throw new IllegalArgumentException("decision must not be null");
        }
        List<MessageEntity> messages = listMessages(conversationId);
        int rewritten = 0;
        for (MessageEntity msg : messages) {
            if (!"assistant".equals(msg.getRole())) continue;
            String raw = msg.getMetadata();
            if (raw == null || raw.isBlank() || !raw.contains("pendingApproval")) continue;

            try {
                // H2's JSON column returns the metadata as a JSON-encoded string
                // (wrapped + escaped) when read through MyBatis. MessageVO.parseMetadataToObject
                // (the read-to-frontend path) already handles this; we mirror the same
                // unwrap here. Without it, readValue tokenizes the leading `"` as a
                // String token and explodes with "Cannot construct LinkedHashMap from
                // String value", silently turning every approve / deny / Stop sweep
                // into a no-op (messagesRewritten=0).
                String json = raw.trim();
                if (json.startsWith("\"") && json.endsWith("\"")) {
                    json = objectMapper.readValue(json, String.class);
                }
                java.util.Map<String, Object> meta = objectMapper.readValue(json,
                        new TypeReference<java.util.Map<String, Object>>() {});
                Object pa = meta.get("pendingApproval");
                if (!(pa instanceof java.util.Map)) continue;
                @SuppressWarnings("unchecked")
                java.util.Map<String, Object> pendingApproval = (java.util.Map<String, Object>) pa;
                Object pid = pendingApproval.get("pendingId");
                if (pid == null || !resolvedPendingIds.contains(String.valueOf(pid))) continue;
                Object pendingStatus = pendingApproval.get("status");
                if (!"pending_approval".equals(String.valueOf(pendingStatus))) continue;

                pendingApproval.put("status", decision.pendingApprovalStatus);
                meta.put("pendingApproval", pendingApproval);

                Object phase = meta.get("currentPhase");
                if ("awaiting_approval".equals(String.valueOf(phase))) {
                    meta.put("currentPhase", "resolved");
                }

                // RFC-067 §4.10 (PR 9): flip the matching toolCall + segment entries
                // inside this message's metadata. Both DENIED and APPROVED need this
                // because the LLM streamed tool_call_started → segment.status='running'
                // before the user's decision arrived, and replay creates a NEW assistant
                // message rather than updating the original — so without this fix the
                // gate message's tool card stays as an orange spinner forever.
                //   DENIED   → success=false + result='[已拒绝]'  → red ✗
                //   APPROVED → success=true  + result='[已批准]'  → green ✓ on the gate
                //              row; the actual execution result still appears in the
                //              replayed assistant message that follows.
                Object toolName = pendingApproval.get("toolName");
                Object toolArgs = pendingApproval.get("arguments");
                String tnStr = toolName == null ? null : String.valueOf(toolName);
                String taStr = toolArgs == null ? null : String.valueOf(toolArgs);
                flipResolvedToolCalls(meta, tnStr, taStr, decision);
                flipResolvedSegments(meta, tnStr, taStr, decision);

                msg.setMetadata(objectMapper.writeValueAsString(meta));
                if ("awaiting_approval".equals(msg.getStatus())) {
                    msg.setStatus(decision.messageStatus);
                }
                messageMapper.updateById(msg);
                rewritten++;
            } catch (Exception e) {
                String preview = raw.length() > 200 ? raw.substring(0, 200) + "..." : raw;
                log.warn("[ConversationService] Failed to rewrite pendingApproval status for message {} " +
                                "(rawLen={}, preview={}): {}",
                        msg.getId(), raw.length(), preview, e.getMessage());
            }
        }
        if (rewritten > 0) {
            log.info("[ConversationService] Reconciled {} message(s) in conversation {} " +
                            "to decision={} (cleared {} ghost pendings)",
                    rewritten, conversationId, decision, resolvedPendingIds.size());
        }
        return rewritten;
    }

    /**
     * Flip the gate message's tool-call entry to a terminal state matching the
     * approval decision (RFC-067 §4.10).
     * <p>
     * Driven by {@link MetadataDecision}:
     * <ul>
     *   <li>{@link MetadataDecision#APPROVED} → {@code status='completed'} +
     *       {@code success=true} + {@code result='[已批准]'}. The actual tool
     *       execution result appears in the replayed assistant message that
     *       follows — not on this gate row.</li>
     *   <li>{@link MetadataDecision#DENIED} → {@code status='completed'} +
     *       {@code success=false} + {@code result='[已拒绝]'}. MessageBubble
     *       renders this as a red ✗.</li>
     * </ul>
     * Both paths flip status off {@code awaiting_approval} / {@code running} so
     * MessageBubble's icon precedence (running > awaiting_approval > success
     * branches) can reach the right terminal icon. Without the flip the card
     * stays as an orange spinner forever — replay creates a new message
     * instead of overwriting the gate row, so nothing else updates it.
     * Best-effort: if metadata.toolCalls is missing or no entry matches, this
     * is a silent no-op.
     */
    @SuppressWarnings("unchecked")
    private void flipResolvedToolCalls(java.util.Map<String, Object> meta,
                                       String toolName, String toolArgs,
                                       MetadataDecision decision) {
        Object tc = meta.get("toolCalls");
        if (!(tc instanceof java.util.List)) return;
        boolean approved = decision == MetadataDecision.APPROVED;
        String resultText = approved ? "[已批准]" : "[已拒绝]";
        for (Object entry : (java.util.List<Object>) tc) {
            if (!(entry instanceof java.util.Map)) continue;
            java.util.Map<String, Object> call = (java.util.Map<String, Object>) entry;
            if (!matchesNameAndArgs(call.get("name"), call.get("arguments"), toolName, toolArgs)) continue;
            Object status = call.get("status");
            if ("awaiting_approval".equals(String.valueOf(status))
                    || "running".equals(String.valueOf(status))) {
                call.put("status", "completed");
            }
            call.put("success", approved ? Boolean.TRUE : Boolean.FALSE);
            call.put("result", resultText);
        }
    }

    /**
     * Same terminal-state flip as {@link #flipResolvedToolCalls} but on the
     * streaming-segments timeline. Segments use {@code toolName} / {@code toolArgs}
     * + {@code toolSuccess} / {@code toolResult} field names (not
     * {@code name} / {@code arguments} / {@code success} / {@code result}); the
     * shape is otherwise symmetric.
     */
    @SuppressWarnings("unchecked")
    private void flipResolvedSegments(java.util.Map<String, Object> meta,
                                      String toolName, String toolArgs,
                                      MetadataDecision decision) {
        Object segs = meta.get("segments");
        if (!(segs instanceof java.util.List)) return;
        boolean approved = decision == MetadataDecision.APPROVED;
        String resultText = approved ? "[已批准]" : "[已拒绝]";
        for (Object entry : (java.util.List<Object>) segs) {
            if (!(entry instanceof java.util.Map)) continue;
            java.util.Map<String, Object> seg = (java.util.Map<String, Object>) entry;
            if (!"tool_call".equals(String.valueOf(seg.get("type")))) continue;
            if (!matchesNameAndArgs(seg.get("toolName"), seg.get("toolArgs"), toolName, toolArgs)) continue;
            Object status = seg.get("status");
            if ("awaiting_approval".equals(String.valueOf(status))
                    || "running".equals(String.valueOf(status))) {
                seg.put("status", "completed");
            }
            seg.put("toolSuccess", approved ? Boolean.TRUE : Boolean.FALSE);
            seg.put("toolResult", resultText);
        }
    }

    private static boolean matchesNameAndArgs(Object actualName, Object actualArgs,
                                              String expectedName, String expectedArgs) {
        if (expectedName == null || actualName == null) return false;
        if (!expectedName.equals(String.valueOf(actualName))) return false;
        // Arguments equality: pendingApproval stores them as the JSON-stringified form
        // produced by the tool-call creator, identical to what's recorded on the
        // toolCall / segment entry. A null comparator on either side falls through.
        if (expectedArgs == null) return true;
        return expectedArgs.equals(String.valueOf(actualArgs));
    }

    @Transactional
    public void removeApprovalPlaceholders(String conversationId) {
        List<MessageEntity> messages = listMessages(conversationId);
        int removed = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            MessageEntity msg = messages.get(i);
            if ("assistant".equals(msg.getRole()) && isApprovalPlaceholder(msg.getContent())) {
                messageMapper.deleteById(msg.getId());
                removed++;
            }
        }
        if (removed > 0) {
            log.info("[ConversationService] Removed {} approval placeholder(s) from conversation {}",
                    removed, conversationId);
        }
    }

    private static boolean isApprovalPlaceholder(String content) {
        return ApprovalPlaceholderUtil.isApprovalPlaceholder(content);
    }

    /**
     * Check whether a conversation row exists.
     *
     * <p>检查会话是否存在。
     */
    public boolean conversationExists(String conversationId) {
        return conversationMapper.selectCount(
                new LambdaQueryWrapper<ConversationEntity>()
                        .eq(ConversationEntity::getConversationId, conversationId)) > 0;
    }

    /**
     * Check whether a user owns the conversation. Direct owners always pass.
     * Shared rows (system / IM / {@code webchat:<visitorId>} principals) are
     * restricted to global admins, with legacy system-owner fallbacks preserved
     * for rows/endpoints that cannot resolve an authenticated user.
     *
     * <p><b>Cross-workspace guard (issue #344).</b> The legacy contract let any
     * logged-in user reach a system / IM / webchat-owned conversation by id —
     * the list endpoints filtered by {@code workspaceId} but the direct-access
     * endpoints did not. Under a multi-tenant model where workspaces are
     * untrusted isolation boundaries, that asymmetry is a cross-workspace
     * authorization gap. This method now also requires, for shared (non-direct)
     * conversations, that the requester actually be a member of the
     * conversation's workspace. Issue #616 tightened this further: workspace
     * membership alone is not enough to read a shared system conversation,
     * because that lets peers in the same workspace see each other's channel
     * or scheduled-job conversations.
     *
     * <p>校验用户是否拥有该会话。直属会话直接放行;共享会话(system / IM / webchat)
     * 仅允许全局管理员查看，避免同 workspace 成员互相看到对话。
     *
     * <p>分支:
     * <ul>
     *   <li>会话不存在 → false</li>
     *   <li>请求者是该会话的直属 owner → true(自己的会话,workspace 隐式一致)</li>
     *   <li>请求者是全局 admin(user.role=admin)→ true(横切覆盖,与具体 workspace 无关)</li>
     *   <li>会话无 workspace_id(老数据)→ 仅看是否 system owner(维持旧行为,避免回归)</li>
     *   <li>请求者用户记录不存在(permitAll 端点的匿名重连)→ 仅看是否 system owner(维持旧行为)</li>
     *   <li>否则 → false</li>
     * </ul>
     *
     * <p>调用方签名不变;调用方若需在不查 DB 的情况下做 admin 例外,可在外层先短路,
     * 但通常让本方法统一处理以避免散落的 admin 例外逻辑。注意:本方法不读
     * {@code X-Workspace-Id} header —— 该 header 客户端可伪造,以 DB 中的成员关系为准。
     */
    public boolean isConversationOwner(String conversationId, String username) {
        ConversationEntity conv = conversationMapper.selectOne(
                new LambdaQueryWrapper<ConversationEntity>()
                        .eq(ConversationEntity::getConversationId, conversationId));
        if (conv == null) {
            return false;
        }
        // 直属 owner 一律放行:会话由该用户创建,workspace 自然一致,无需再做成员校验。
        if (username != null && username.equals(conv.getUsername())) {
            return true;
        }
        // 共享会话(system / IM / webchat owner)以下收紧。
        Long convWorkspaceId = conv.getWorkspaceId();
        UserEntity requester = authService.findByUsername(username);
        // 全局 admin 横切放行,覆盖所有 workspace。
        if (requester != null && "admin".equalsIgnoreCase(requester.getRole())) {
            return true;
        }
        // 老数据无 workspace_id,或请求者为匿名(permitAll 端点重连场景):维持旧行为,
        // 仅 system owner 可见。避免数据迁移未完成或匿名流式场景下回归。
        if (convWorkspaceId == null || requester == null) {
            return SYSTEM_USER.equals(conv.getUsername());
        }
        // #616: workspace membership alone is not ownership.
        return false;
    }

    /**
     * Look up a conversation by its string (UUID-style) id, returning the
     * full entity or {@code null} when not found. Read-only — does not
     * create or mutate.
     *
     * <p>Callers that need to derive {@code agentId} / {@code workspaceId}
     * from a conversation (so the request cannot lie about either) should
     * use this rather than re-running the {@code LambdaQueryWrapper}
     * boilerplate inline.
     */
    public ConversationEntity findByConversationId(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        return conversationMapper.selectOne(
                new LambdaQueryWrapper<ConversationEntity>()
                        .eq(ConversationEntity::getConversationId, conversationId));
    }

    /** Validate the agent binding of workspace-wide scheduled-task evidence. */
    public boolean isAgentInWorkspace(Long agentId, Long workspaceId) {
        if (agentId == null || workspaceId == null) return false;
        var agent = agentMapper.selectById(agentId);
        return agent != null && workspaceId.equals(agent.getWorkspaceId());
    }

    /** User-facing Chat endpoints may not append turns to worker evidence sessions. */
    public boolean isUserMessageAllowed(String conversationId) {
        ConversationEntity conversation = findByConversationId(conversationId);
        return !isTeamWorkerConversation(conversation);
    }

    /** Canonical server-side worker classification, including bounded legacy fallback. */
    public static boolean isTeamWorkerConversation(ConversationEntity conversation) {
        if (conversation == null) {
            return false;
        }
        return "team_worker".equals(conversation.getConversationKind())
                || conversation.getConversationId() != null
                && conversation.getConversationId().startsWith("team-task-");
    }

    /**
     * Get the persisted stream status for a conversation.
     *
     * <p>获取会话的持久化流状态。
     */
    public String getStreamStatus(String conversationId) {
        ConversationEntity conv = conversationMapper.selectOne(
                new LambdaQueryWrapper<ConversationEntity>()
                        .eq(ConversationEntity::getConversationId, conversationId));
        return conv != null ? conv.getStreamStatus() : null;
    }

    /**
     * Clean up the attachment files associated with a conversation.
     * <p>
     * Walks every candidate upload root (the workspace/agent-aware root plus the
     * default root) and deletes that conversation's attachment directory under
     * each, so attachments are removed whether they landed in the new workspace
     * directory or the pre-migration default directory.
     */
    public void cleanAttachmentFiles(String conversationId) {
        // Strict-mode retention is operator-managed until descriptor-relative deletion is available.
        if (vip.mate.workspace.core.service.MemberFileIsolation.isEnabled()) return;
        if (conversationId == null || conversationId.isBlank()) {
            // A blank id would resolve to the upload root itself and wipe every
            // conversation's attachments — never walk/delete a bare root.
            return;
        }
        boolean cleanedAny = false;
        // resolveCandidateConversationDirs sanitizes the id for the path segment
        // (so ids like "wecom:XXXX" clean correctly on Windows) and also probes
        // the raw-id dir for pre-fix Linux uploads.
        for (Path dir : chatUploadLocationResolver.resolveCandidateConversationDirs(conversationId)) {
            if (!Files.exists(dir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (IOException e) {
                                log.warn("Failed to delete attachment file: {}", p, e);
                            }
                        });
                cleanedAny = true;
            } catch (IOException e) {
                log.warn("Failed to walk attachment directory for conversation: {}", conversationId, e);
            }
        }
        if (cleanedAny) {
            log.info("Cleaned attachment files for conversation: {}", conversationId);
        }
    }
}
