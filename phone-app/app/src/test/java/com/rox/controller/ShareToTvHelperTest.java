package com.rox.controller;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ShareToTvHelperTest {

    @Test
    public void extractsAndClassifiesYouTubeAndGeneralWebUrls() {
        ShareToTvHelper.ShareTarget yt1 = ShareToTvHelper.classify("Watch this https://youtu.be/dQw4w9WgXcQ!");
        assertEquals(ShareToTvHelper.Route.YOUTUBE, yt1.route);
        assertEquals("https://youtu.be/dQw4w9WgXcQ", yt1.url);

        ShareToTvHelper.ShareTarget yt2 = ShareToTvHelper.classify("https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assertEquals(ShareToTvHelper.Route.YOUTUBE, yt2.route);

        ShareToTvHelper.ShareTarget yt3 = ShareToTvHelper.classify("https://music.youtube.com/watch?v=abc12345678");
        assertEquals(ShareToTvHelper.Route.YOUTUBE, yt3.route);

        ShareToTvHelper.ShareTarget web1 = ShareToTvHelper.classify("Check this https://example.com/news.");
        assertEquals(ShareToTvHelper.Route.WEB, web1.route);
        assertEquals("https://example.com/news", web1.url);

        ShareToTvHelper.ShareTarget web2 = ShareToTvHelper.classify("http://docs.example.org/guide");
        assertEquals(ShareToTvHelper.Route.WEB, web2.route);
        assertEquals("http://docs.example.org/guide", web2.url);
    }

    @Test
    public void rejectsDangerousSchemesMetacharactersControlCharsAndEmptyText() {
        String[] rejected = {
                "",
                "   ",
                null,
                "just plain text without a link",
                "file:///etc/passwd",
                "javascript:alert(1)",
                "intent://scan/#Intent;scheme=zxing;end",
                "content://com.android.contacts/data",
                "data:text/html,<script>alert(1)</script>",
                "https://example.com/a;id",
                "https://example.com/a|cat",
                "https://example.com/a&b=1",
                "https://example.com/`whoami`",
                "https://example.com/$HOME",
                "https://example.com/<tag>",
                "https://user:pass@example.com/",
                "https://example.com/\ninjected",
                "https://localhost/admin"
        };
        for (String raw : rejected) {
            ShareToTvHelper.ShareTarget res = ShareToTvHelper.classify(raw);
            assertEquals("Expected REJECTED for: " + raw, ShareToTvHelper.Route.REJECTED, res.route);
            assertFalse(res.error.isEmpty());
        }
    }
}
