package vip.mate.channel.weixin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pin the alignment between {@code WeixinChannelAdapter.inboundConversationId}
 * and {@code ChannelMessageRouter.buildConversationId}.
 *
 * <p>These two compute the same logical conversation id from different code
 * paths: the adapter pre-computes it to choose the per-conversation
 * upload directory <em>before</em> the ChannelMessage exists, and the router
 * computes it from the ChannelMessage downstream. They MUST agree on the
 * same string, otherwise inbound media is saved under one directory while
 * messages persist under a different conversationId - and the
 * {@code /api/v1/chat/files/{convId}/{storedName}} endpoint's owner check
 * fails for every fetch (403, broken images).
 *
 * <p>The format both produce: {@code weixin:{channelId}:{groupId}} for groups,
 * {@code weixin:{channelId}:{fromUserId}} for 1:1 - no {@code group:} infix.
 * The {@code channelId} segment scopes the id to one channel row (hence one
 * workspace) so the same sender on two workspaces' weixin channels never
 * collides into one conversation.
 */
class WeixinInboundConversationIdTest {

    private static final Long CHANNEL_ID = 2056987497408438274L;

    private static String inboundConversationId(String fromUserId, String groupId, Long channelId) throws Exception {
        Method m = WeixinChannelAdapter.class.getDeclaredMethod(
                "inboundConversationId", String.class, String.class, Long.class);
        m.setAccessible(true);
        return (String) m.invoke(null, fromUserId, groupId, channelId);
    }

    /** Mirror of ChannelMessageRouter#buildConversationId for cross-checking. */
    private static String routerConversationId(String identifier) {
        return "weixin:" + CHANNEL_ID + ":" + identifier;
    }

    @Test
    @DisplayName("group: weixin:{channelId}:{groupId} (no 'group:' infix, matches router)")
    void groupChatIdFormat() throws Exception {
        // The group branch keys on groupId (passed as chatId) and carries no
        // "group:" infix, because the router doesn't add one either.
        assertEquals("weixin:" + CHANNEL_ID + ":12345678@im.chat",
                inboundConversationId("o9cq80yWEPaNzXzALB_EkzuDhy3L@im.wechat", "12345678@im.chat", CHANNEL_ID));
    }

    @Test
    @DisplayName("1:1: weixin:{channelId}:{fromUserId} (missing, empty and blank group_id all mean 1:1)")
    void singleChatSenderFormat() throws Exception {
        // iLink omits group_id for 1:1 chats and the adapter reads it as "":
        // every blank form must fall back to the sender id.
        String fromUserId = "o9cq80yWEPaNzXzALB_EkzuDhy3L@im.wechat";
        assertEquals("weixin:" + CHANNEL_ID + ":" + fromUserId,
                inboundConversationId(fromUserId, null, CHANNEL_ID));
        assertEquals("weixin:" + CHANNEL_ID + ":" + fromUserId,
                inboundConversationId(fromUserId, "", CHANNEL_ID));
        assertEquals("weixin:" + CHANNEL_ID + ":" + fromUserId,
                inboundConversationId(fromUserId, "  ", CHANNEL_ID));
    }

    @Test
    @DisplayName("exact-equal to ChannelMessageRouter.buildConversationId for group and 1:1")
    void matchesRouterFormat() throws Exception {
        // Router's identifier picker:
        //   chatId != null  -> "{channelType}:{channelId}:{chatId}"   (group)
        //   chatId == null  -> "{channelType}:{channelId}:{senderId}" (single)
        // Inbound side passes groupId as chatId for groups, null for 1:1.
        // Both must arrive at the same string, exact-equal.
        assertEquals(routerConversationId("group-xyz"),
                inboundConversationId("Alice", "group-xyz", CHANNEL_ID));
        assertEquals(routerConversationId("Alice"),
                inboundConversationId("Alice", null, CHANNEL_ID));
    }

    @Test
    @DisplayName("null channelId keeps the legacy two-segment form (router's null branch)")
    void nullChannelIdFallsBackToLegacyTwoSegments() throws Exception {
        assertEquals("weixin:group-abc", inboundConversationId("Alice", "group-abc", null));
        assertEquals("weixin:Alice", inboundConversationId("Alice", null, null));
    }
}
