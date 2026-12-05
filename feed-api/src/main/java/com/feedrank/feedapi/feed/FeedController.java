package com.feedrank.feedapi.feed;

import com.feedrank.feedapi.common.web.RequestIdFilter;
import com.feedrank.feedapi.feed.session.FeedCursor;
import com.feedrank.feedapi.user.DemoAuthInterceptor;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/feed")
public class FeedController {

    static final int DEFAULT_LIMIT = 20;

    /**
     * 1–50 in plain decimal. Binding straight to {@code int} would go through {@code Integer.decode},
     * which accepts "0x10" and "+5"; Spring would also turn an empty "limit=" into the default.
     */
    static final String LIMIT_PATTERN = "[1-9]|[1-4][0-9]|50";

    private final FeedService feedService;

    public FeedController(FeedService feedService) {
        this.feedService = feedService;
    }

    /**
     * No cursor starts a new session; a cursor fetches that page of its session. The caller is resolved
     * from the demo token by {@link DemoAuthInterceptor} before this method (and its validation) runs.
     * On a retry, the committed page is returned whatever {@code limit} says.
     */
    @GetMapping
    public FeedResponse getFeed(
            @RequestParam(name = "limit", required = false)
            @Pattern(regexp = LIMIT_PATTERN, message = "limit must be an integer from 1 to 50")
            String limit,
            @RequestParam(name = "cursor", required = false)
            @Pattern(regexp = FeedCursor.PARAM_PATTERN, message = "cursor is malformed")
            String cursor,
            @RequestAttribute(DemoAuthInterceptor.USER_ID_ATTRIBUTE) long userId,
            @RequestAttribute(RequestIdFilter.ATTRIBUTE) String requestId) {
        int pageSize = limit == null ? DEFAULT_LIMIT : Integer.parseInt(limit);
        return cursor == null
                ? feedService.firstPage(requestId, userId, pageSize)
                : feedService.page(requestId, userId, FeedCursor.parse(cursor), pageSize);
    }
}
