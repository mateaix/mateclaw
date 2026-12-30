package vip.mate.common.net;

import java.util.Arrays;
import java.util.Set;

/** Addresses in fal.ai's request queue, shared by the fal image and video providers. */
public final class FalQueueUrls {

    private static final String QUEUE_BASE = "https://queue.fal.run";

    /** Model ids under these prefixes carry one more segment before the endpoint path. */
    private static final Set<String> NAMESPACES = Set.of("workflows", "comfy");

    private FalQueueUrls() {
    }

    /**
     * Result address of a queued request; append {@code /status} for its status. fal serves both under
     * the app alone ({@code fal-ai/flux}): with the endpoint path that a request is submitted to
     * ({@code fal-ai/flux/dev}) they answer 405 with an empty body.
     */
    public static String request(String model, String requestId) {
        String[] segments = model.split("/");
        int appLength = Math.min(segments.length, NAMESPACES.contains(segments[0]) ? 3 : 2);
        String app = String.join("/", Arrays.copyOf(segments, appLength));
        return QUEUE_BASE + "/" + app + "/requests/" + requestId;
    }
}
