package com.ab.adscroller;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

public class AdService extends AccessibilityService {
    private static final String TAG = "AdScroller";
    private static final String IG = "com.instagram.android";
    private static final String ID_PREFIX = IG + ":id/";

    // Exact match for standalone badge pills ("Ad" / "Sponsored")
    private static final Pattern EXACT_AD = Pattern.compile("^(Ad|AD|Sponsored|SPONSORED)$");
    // Word-boundary match for compound headers ("Sponsored · Paid partnership", etc.)
    private static final Pattern AD = Pattern.compile(
        "(?<![\\p{L}\\p{N}_.@#])(Ad|AD|Sponsored|SPONSORED)(?![\\p{L}\\p{N}_.])");
    private static final Pattern USERNAME = Pattern.compile("^[a-z0-9._]{3,30}$");

    private static final int MAX_LABEL = 60;
    private static final long EVENT_DEBOUNCE_MS = 60;
    // Fast initial peek lets back-to-back ads skip quickly without waiting unnecessarily,
    // while VERIFY_MS gates retries so slow transitions (e.g. DPA story cube-flip) never double-swipe.
    private static final long STORY_SETTLE_MS = 280;
    private static final long STORY_VERIFY_MS = 680;
    private static final long REEL_SETTLE_MS = 260;
    private static final long REEL_VERIFY_MS = 620;
    private static final long POST_SETTLE_MS = 85;
    private static final long POST_VERIFY_MS = 520;
    private static final long REJECT_RETRY_MS = 200;
    private static final long CANCEL_RETRY_MS = 420;
    private static final long POST_ALIGN_TIMEOUT_MS = 1800;
    private static final long SKIPPED_TTL_MS = 30L * 60L * 1000L; // 30 min session memory
    private static final int MAX_SKIPPED_MEMORY = 150;
    private static final int MAX_ALIGN_STEPS = 4;
    private static final int MAX_COMPLETED_RETRIES = 1;
    private static final int MAX_REJECT_RETRIES = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean pending = false;
    private boolean gestureInFlight = false;
    private long nextAllowedCheckAt = 0;

    // Session allowlist of ads already skipped (or exhausted) so scrolling back lets the user view them
    private final LinkedHashMap<String, Long> skippedAds = new LinkedHashMap<>();

    // Active skip attempt state (distinguishes failed/ignored swipes from user scroll-back)
    private String activeKey = null;
    private boolean activeHasStableId = false;
    private long activeVerifyAt = 0;
    private int activeCompletedSwipes = 0;
    private int activeRejects = 0;
    private int activePostTopBeforeSwipe = Integer.MIN_VALUE;

    // Post header alignment state
    private boolean alignActive = false;
    private String alignAdKey = null;
    private int alignSteps = 0;
    private long alignDeadline = 0;
    private int alignTargetY = 0;
    private int alignListTop = 0;
    private int alignListBottom = 0;
    private int lastAdHeaderTopBeforeScroll = Integer.MIN_VALUE;

    private static final class PostMatch {
        final Rect headerRect;
        final String key;
        final int nextHeaderTop; // Integer.MIN_VALUE if not bound yet
        final int adBottomEstimate;
        final int listTop;
        final int listBottom;
        final boolean actionBarVisible;
        final int actionBarBottom;

        PostMatch(Rect headerRect, String key, int nextHeaderTop, int adBottomEstimate,
                  int listTop, int listBottom, boolean actionBarVisible, int actionBarBottom) {
            this.headerRect = headerRect;
            this.key = key;
            this.nextHeaderTop = nextHeaderTop;
            this.adBottomEstimate = adBottomEstimate;
            this.listTop = listTop;
            this.listBottom = listBottom;
            this.actionBarVisible = actionBarVisible;
            this.actionBarBottom = actionBarBottom;
        }
    }

    private String lastMatchReason = "";

    private final Runnable check = new Runnable() {
        @Override public void run() {
            pending = false;
            if (gestureInFlight) return;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            CharSequence pkg = root.getPackageName();
            if (pkg == null || !IG.contentEquals(pkg)) {
                resetTransientState();
                return;
            }
            DisplayMetrics m = getScreenMetrics();

            // 1) If we're finishing a precision alignment on a feed post, run it first
            if (alignActive) {
                if (System.currentTimeMillis() > alignDeadline || alignSteps >= MAX_ALIGN_STEPS) {
                    if (alignAdKey != null) markSkipped(alignAdKey);
                    clearActive();
                    clearAlign();
                } else if (continuePostAlignment(root, m)) {
                    return;
                }
            }

            // 2) Active full-screen Stories viewer
            AccessibilityNodeInfo storyRoot = findCenteredById(root, "reel_viewer_root", m, true);
            if (storyRoot != null) {
                clearAlign();
                String storyAdKey = detectStoryAd(storyRoot, m);
                if (storyAdKey != null) {
                    handleSkip("story", storyAdKey, m, null);
                } else {
                    noteNonAdSeen();
                }
                return;
            }

            // 3) Active full-screen Reels viewer
            AccessibilityNodeInfo clipsRoot = findCenteredById(root, "clips_viewer_container", m, true);
            if (clipsRoot != null) {
                clearAlign();
                String reelAdKey = detectReelAd(clipsRoot, m);
                if (reelAdKey != null) {
                    handleSkip("reel", reelAdKey, m, null);
                } else {
                    noteNonAdSeen();
                }
                return;
            }

            // 4) Post feeds (Home, Following, Explore, Profile)
            PostMatch post = detectPostAd(root, m);
            if (post != null) {
                handleSkip("post", post.key, m, post);
            } else {
                noteNonAdSeen();
            }
        }
    };

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (gestureInFlight) return;
        if (pending) return;
        pending = true;
        long now = System.currentTimeMillis();
        long wait = Math.max(EVENT_DEBOUNCE_MS, nextAllowedCheckAt - now);
        handler.postDelayed(check, wait);
    }

    private void scheduleCheck(long delayMs) {
        handler.removeCallbacks(check);
        nextAllowedCheckAt = System.currentTimeMillis() + delayMs;
        pending = true;
        handler.postDelayed(check, delayMs);
    }

    private void resetTransientState() {
        clearAlign();
        // If we left Instagram right after skipping an ad, remember it so returning lets the user view it
        if (activeKey != null && activeHasStableId) {
            markSkipped(activeKey);
        }
        clearActive();
    }

    private void clearActive() {
        activeKey = null;
        activeHasStableId = false;
        activeVerifyAt = 0;
        activeCompletedSwipes = 0;
        activeRejects = 0;
        activePostTopBeforeSwipe = Integer.MIN_VALUE;
    }

    private void clearAlign() {
        alignActive = false;
        alignAdKey = null;
        alignSteps = 0;
        alignDeadline = 0;
        lastAdHeaderTopBeforeScroll = Integer.MIN_VALUE;
    }

    private void markSkipped(String key) {
        if (key == null || key.isEmpty() || key.endsWith(":unknown")) return;
        long now = System.currentTimeMillis();
        // Refresh insertion order so active ads stay newest
        skippedAds.remove(key);
        skippedAds.put(key, now);
        while (skippedAds.size() > MAX_SKIPPED_MEMORY) {
            String oldest = skippedAds.keySet().iterator().next();
            skippedAds.remove(oldest);
        }
    }

    private boolean isSkippedRecently(String key, long now) {
        Long ts = skippedAds.get(key);
        if (ts == null) return false;
        if (now - ts > SKIPPED_TTL_MS) {
            skippedAds.remove(key);
            return false;
        }
        return true;
    }

    private void noteNonAdSeen() {
        // As soon as we see real (non-ad) content after a skip attempt, the skip succeeded:
        // record that exact ad in skippedAds so scrolling back to it never auto-skips it again!
        if (!alignActive && activeKey != null) {
            if (activeHasStableId) {
                markSkipped(activeKey);
                Log.d(TAG, "Confirmed skipped (allow scroll-back): " + activeKey);
            }
            clearActive();
        }
    }

    private void handleSkip(String type, String rawId, DisplayMetrics m, PostMatch post) {
        long now = System.currentTimeMillis();
        boolean hasStableId = rawId != null && !rawId.isEmpty();
        String key = type + ":" + (hasStableId ? rawId : "unknown");

        // 1) User scrolled back to an ad we already skipped earlier -> leave it completely alone!
        if (hasStableId && isSkippedRecently(key, now)) {
            return;
        }

        // 2) Same ad we're currently trying to skip (not yet confirmed gone)
        int swipeVariant = 0;
        boolean sameActive = key.equals(activeKey);
        if (sameActive) {
            // Wait until the full verify window has elapsed before assuming the swipe failed
            // (prevents double-swiping during slow Story cube-flips / Reel snap animations).
            if (activeCompletedSwipes > 0 && now < activeVerifyAt) {
                long remaining = Math.max(80L, activeVerifyAt - now);
                scheduleCheck(remaining);
                return;
            }
            // For posts, if the header barely moved, the swipe truly didn't take effect
            if ("post".equals(type) && post != null && activePostTopBeforeSwipe != Integer.MIN_VALUE
                    && Math.abs(post.headerRect.top - activePostTopBeforeSwipe) >= 40) {
                // Swipe DID move the post — continue aligning / wait instead of treating as stuck
                activePostTopBeforeSwipe = post.headerRect.top;
            }
            if (activeCompletedSwipes > MAX_COMPLETED_RETRIES || activeRejects >= MAX_REJECT_RETRIES) {
                if (hasStableId) {
                    markSkipped(key);
                }
                Log.d(TAG, "Giving up after retry on " + key);
                clearActive();
                return;
            }
            // Use alternate swipe lane/timing on retry in case a sticker or edge intercepted the first
            swipeVariant = (activeCompletedSwipes > 0) ? 1 : 0;
        } else {
            // Back-to-back ads: seeing a *different* ad proves the previous ad was skipped!
            if (activeKey != null && activeHasStableId) {
                markSkipped(activeKey);
                Log.d(TAG, "Confirmed skipped (next ad): " + activeKey);
            }
            activeKey = key;
            activeHasStableId = hasStableId;
            activeVerifyAt = 0;
            activeCompletedSwipes = 0;
            activeRejects = 0;
            activePostTopBeforeSwipe = (post != null) ? post.headerRect.top : Integer.MIN_VALUE;
        }

        if ("story".equals(type)) {
            Log.d(TAG, (swipeVariant > 0 ? "Retry " : "Skip ") + key + " [" + lastMatchReason + "]");
            activeVerifyAt = now + STORY_VERIFY_MS;
            swipeStory(m, swipeVariant);
        } else if ("reel".equals(type)) {
            Log.d(TAG, (swipeVariant > 0 ? "Retry " : "Skip ") + key + " [" + lastMatchReason + "]");
            activeVerifyAt = now + REEL_VERIFY_MS;
            swipeReel(m, swipeVariant);
        } else if (post != null) {
            Log.d(TAG, (swipeVariant > 0 ? "Retry " : "Skip ") + key + " top=" + post.headerRect.top
                + " next=" + post.nextHeaderTop + " [" + lastMatchReason + "]");
            activeVerifyAt = now + POST_VERIFY_MS;
            activePostTopBeforeSwipe = post.headerRect.top;
            skipAndAlignPost(post, key, m);
        }
    }

    // -------------------------------------------------------------------------
    // Story Detection (scoped strictly to centered page inside reel_viewer_root)
    // -------------------------------------------------------------------------
    private String detectStoryAd(AccessibilityNodeInfo storyRoot, DisplayMetrics m) {
        boolean isAd = false;

        // Primary: Instagram 460 explicit story-ad view IDs (centered page only)
        if (findCenteredById(storyRoot, "reel_item_sponsored_label_footer_pill", m, false) != null) {
            isAd = true;
            lastMatchReason = "id:reel_item_sponsored_label_footer_pill";
        } else if (findCenteredById(storyRoot, "reel_viewer_sponsored_timestamp", m, false) != null) {
            isAd = true;
            lastMatchReason = "id:reel_viewer_sponsored_timestamp";
        } else if (findCenteredById(storyRoot, "dpa_scrollable_showcase_scroll", m, false) != null) {
            isAd = true;
            lastMatchReason = "id:dpa_scrollable_showcase_scroll";
        } else if (findCenteredById(storyRoot, "sponsored_reel_disclaimer_on_media", m, false) != null) {
            isAd = true;
            lastMatchReason = "id:sponsored_reel_disclaimer_on_media";
        } else {
            // Fallback: check header and footer toolbar text ONLY (never media stickers!)
            AccessibilityNodeInfo header = findCenteredById(storyRoot, "reel_viewer_header", m, false);
            if (header != null && hasAdLabel(header, m, "reel_viewer_title", 0)) {
                isAd = true;
                lastMatchReason = "story_header";
            }
            if (!isAd) {
                AccessibilityNodeInfo footer = findCenteredById(storyRoot, "reel_item_toolbar_footer_container", m, false);
                if (footer != null && hasAdLabel(footer, m, null, 0)) {
                    isAd = true;
                    lastMatchReason = "story_footer";
                }
            }
        }

        if (!isAd) return null;
        AccessibilityNodeInfo title = findCenteredById(storyRoot, "reel_viewer_title", m, false);
        String name = safeText(title);
        if (!name.isEmpty()) return name;
        return findFallbackName(storyRoot, m);
    }

    // -------------------------------------------------------------------------
    // Reel Detection (scoped strictly to centered page inside clips_viewer_container)
    // -------------------------------------------------------------------------
    private String detectReelAd(AccessibilityNodeInfo clipsRoot, DisplayMetrics m) {
        boolean isAd = false;

        // Primary: explicit reel-ad media container / disclaimer view IDs
        if (findCenteredById(clipsRoot, "clips_single_image_ads_media_content", m, false) != null) {
            isAd = true;
            lastMatchReason = "id:clips_single_image_ads_media_content";
        } else if (findCenteredById(clipsRoot, "sponsored_reel_disclaimer_on_media", m, false) != null) {
            isAd = true;
            lastMatchReason = "id:sponsored_reel_disclaimer_on_media";
        } else {
            // In Instagram Reels, the standalone "Ad" badge sits right inside clips_ufi_component
            // directly under clips_ufi_more_button_component. Use exact badge match to avoid
            // false positives on audio titles, locations, or comment counts.
            AccessibilityNodeInfo ufi = findCenteredById(clipsRoot, "clips_ufi_component", m, false);
            if (ufi != null && hasExactAdBadge(ufi, m, 0)) {
                isAd = true;
                lastMatchReason = "ufi_exact";
            }
            // Fallback: check clips_media_info_component strictly for standalone badge text
            // (skipping captions, usernames, and audio titles)
            if (!isAd) {
                AccessibilityNodeInfo info = findCenteredById(clipsRoot, "clips_media_info_component", m, false);
                if (info != null && hasExactAdBadgeSkipping(info, m, "clips_caption_component", "clips_author_username", 0)) {
                    isAd = true;
                    lastMatchReason = "info_exact";
                }
            }
        }

        if (!isAd) return null;
        AccessibilityNodeInfo author = findCenteredById(clipsRoot, "clips_author_username", m, false);
        String name = safeText(author);
        // Append a short caption fingerprint so scrolling back allows viewing *this* specific reel ad,
        // while a different ad from the same advertiser later is still skipped.
        AccessibilityNodeInfo cap = findCenteredById(clipsRoot, "clips_caption_component", m, false);
        String capSig = extractShortCaption(cap);
        if (!name.isEmpty()) {
            return capSig.isEmpty() ? name : (name + "|" + capSig);
        }
        String fb = findFallbackName(clipsRoot, m);
        if (!fb.isEmpty()) {
            return capSig.isEmpty() ? fb : (fb + "|" + capSig);
        }
        return "";
    }

    private String extractShortCaption(AccessibilityNodeInfo node) {
        if (node == null) return "";
        String t = findFirstNonEmptyText(node, 0);
        if (t.isEmpty()) return "";
        String norm = t.toLowerCase().replaceAll("\\s+", " ").trim();
        return norm.length() > 28 ? norm.substring(0, 28) : norm;
    }

    private String findFirstNonEmptyText(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 8) return "";
        String s = safeText(n);
        if (!s.isEmpty()) return s;
        for (int i = 0; i < n.getChildCount(); i++) {
            String f = findFirstNonEmptyText(n.getChild(i), depth + 1);
            if (!f.isEmpty()) return f;
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // Feed Post Detection (Home, Following, Explore, Profile)
    // -------------------------------------------------------------------------
    private PostMatch detectPostAd(AccessibilityNodeInfo root, DisplayMetrics m) {
        Rect listBounds = findFeedListBounds(root, m);
        int listTop = listBounds != null ? listBounds.top : getStatusBarFallback(m);
        int listBottom = listBounds != null ? listBounds.bottom : m.heightPixels;

        AccessibilityNodeInfo actionBar = findCenteredById(root, "action_bar_LinearLayout", m, false);
        boolean actionBarVisible = false;
        int actionBarBottom = listTop;
        if (actionBar != null) {
            Rect abr = new Rect();
            actionBar.getBoundsInScreen(abr);
            if (abr.height() > 0 && abr.bottom > listTop + 24 && abr.top < listTop + abr.height()) {
                actionBarVisible = true;
                actionBarBottom = abr.bottom;
            }
        }

        List<AccessibilityNodeInfo> headers = collectVisibleHeaders(root, m);
        if (headers.isEmpty()) {
            return null;
        }

        // Only auto-skip an ad once its header reaches the upper half of the feed (<= 46%).
        // This prevents blowing past a normal post sitting above the ad (including a normal post
        // sandwiched between two ads) before the user gets to read it.
        int skipThreshold = listTop + Math.round((listBottom - listTop) * 0.46f);
        for (int i = 0; i < headers.size(); i++) {
            AccessibilityNodeInfo header = headers.get(i);
            if (!isHeaderAd(header, m)) continue;

            Rect hr = new Rect();
            header.getBoundsInScreen(hr);
            if (hr.top > skipThreshold) {
                continue;
            }

            String name = extractPostUsername(header);
            int nextHeaderTop = Integer.MIN_VALUE;
            for (int j = i + 1; j < headers.size(); j++) {
                Rect nr = new Rect();
                headers.get(j).getBoundsInScreen(nr);
                if (nr.top > hr.bottom + 8) {
                    nextHeaderTop = nr.top;
                    break;
                }
            }

            // Do not skip past a "Suggested reels" carousel placed between the ad and next post
            AccessibilityNodeInfo listNode = findFeedListNode(root, m);
            int suggestedTop = findSuggestedReelsTop(listNode != null ? listNode : root, m,
                hr.bottom + 8, nextHeaderTop);
            if (suggestedTop != Integer.MIN_VALUE) {
                nextHeaderTop = suggestedTop;
            }

            int adBottomEstimate = listBottom;
            if (nextHeaderTop != Integer.MIN_VALUE) {
                adBottomEstimate = nextHeaderTop;
            }
            return new PostMatch(hr, name, nextHeaderTop, adBottomEstimate,
                listTop, listBottom, actionBarVisible, actionBarBottom);
        }

        return null;
    }

    private boolean isHeaderAd(AccessibilityNodeInfo header, DisplayMetrics m) {
        // Primary: Instagram 460 puts "Ad" / "Sponsored" in secondary_label right under username
        AccessibilityNodeInfo secondary = findFirstById(header, "secondary_label", 0);
        if (secondary != null && (matchesAd(secondary.getText()) || matchesAd(secondary.getContentDescription()))) {
            lastMatchReason = "secondary_label:\"" + safeText(secondary) + "\"";
            return true;
        }
        // Fallback: any non-username text/desc node inside row_feed_profile_header
        if (hasAdLabel(header, m, "row_feed_photo_profile_name", 0)) {
            lastMatchReason = "header_fallback";
            return true;
        }
        return false;
    }

    private String extractPostUsername(AccessibilityNodeInfo header) {
        AccessibilityNodeInfo nameNode = findFirstById(header, "row_feed_photo_profile_name", 0);
        String s = safeText(nameNode);
        if (!s.isEmpty()) return s;
        return findFallbackName(header, null);
    }

    private List<AccessibilityNodeInfo> collectVisibleHeaders(AccessibilityNodeInfo root, DisplayMetrics m) {
        List<AccessibilityNodeInfo> result = new ArrayList<>();
        List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByViewId(ID_PREFIX + "row_feed_profile_header");
        if (found != null) {
            Rect r = new Rect();
            for (AccessibilityNodeInfo n : found) {
                if (n == null || !n.isVisibleToUser()) continue;
                n.getBoundsInScreen(r);
                if (isCenteredOnScreen(r, m)) {
                    result.add(n);
                }
            }
        }
        Collections.sort(result, new Comparator<AccessibilityNodeInfo>() {
            @Override public int compare(AccessibilityNodeInfo a, AccessibilityNodeInfo b) {
                Rect ra = new Rect();
                Rect rb = new Rect();
                a.getBoundsInScreen(ra);
                b.getBoundsInScreen(rb);
                return Integer.compare(ra.top, rb.top);
            }
        });
        return result;
    }

    private AccessibilityNodeInfo findFeedListNode(AccessibilityNodeInfo root, DisplayMetrics m) {
        List<AccessibilityNodeInfo> lists = root.findAccessibilityNodeInfosByViewId("android:id/list");
        if (lists != null) {
            Rect r = new Rect();
            for (AccessibilityNodeInfo n : lists) {
                if (n == null || !n.isVisibleToUser()) continue;
                n.getBoundsInScreen(r);
                if (isCenteredOnScreen(r, m) && r.height() > m.heightPixels * 0.5f) {
                    return n;
                }
            }
        }
        return findCenteredById(root, "sticky_header_list", m, true);
    }

    private Rect findFeedListBounds(AccessibilityNodeInfo root, DisplayMetrics m) {
        AccessibilityNodeInfo list = findFeedListNode(root, m);
        if (list != null) {
            Rect r = new Rect();
            list.getBoundsInScreen(r);
            return r;
        }
        return null;
    }

    /**
     * Finds the top edge of a visible "Suggested reels" carousel section strictly between
     * minTop and maxTop (if maxTop != MIN_VALUE) so skipping an ad stops cleanly above it.
     */
    private int findSuggestedReelsTop(AccessibilityNodeInfo scope, DisplayMetrics m, int minTop, int maxTop) {
        if (scope == null) return Integer.MIN_VALUE;
        List<AccessibilityNodeInfo> hits = scope.findAccessibilityNodeInfosByText("Suggested reels");
        if (hits == null || hits.isEmpty()) return Integer.MIN_VALUE;
        int best = Integer.MIN_VALUE;
        int padTop = Math.round(14 * m.density);
        Rect r = new Rect();
        for (AccessibilityNodeInfo n : hits) {
            if (n == null || !n.isVisibleToUser()) continue;
            String txt = safeText(n);
            if (!"suggested reels".equalsIgnoreCase(txt)) continue;
            n.getBoundsInScreen(r);
            if (!isCenteredOnScreen(r, m)) continue;
            int candidate = Math.max(minTop, r.top - padTop);
            if (r.top <= minTop) continue;
            if (maxTop != Integer.MIN_VALUE && r.top >= maxTop) continue;
            if (best == Integer.MIN_VALUE || candidate < best) {
                best = candidate;
            }
        }
        return best;
    }

    // -------------------------------------------------------------------------
    // Post Skip & Precision Alignment
    // -------------------------------------------------------------------------
    private void skipAndAlignPost(PostMatch post, String key, DisplayMetrics m) {
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        boolean autoAlign = prefs.getBoolean("auto_align", true);

        if (!autoAlign) {
            int percent = prefs.getInt("length", 50);
            int fallbackPx = Math.round(m.heightPixels * (percent / 100f));
            clearAlign();
            performControlledScroll(fallbackPx, post.listTop, post.listBottom, m, false);
            return;
        }

        // Scrolling down past an ad collapses main_feed_action_bar, so the next post aligns
        // flush right at listTop (just below the status bar cutout).
        int targetY = post.listTop;
        int desiredDelta;
        if (post.nextHeaderTop != Integer.MIN_VALUE) {
            desiredDelta = post.nextHeaderTop - targetY;
        } else {
            // Giant ad whose bottom extends offscreen — scroll past its visible bottom first,
            // then align precisely as soon as the next header binds.
            desiredDelta = Math.max(post.adBottomEstimate - targetY, Math.round(m.heightPixels * 0.65f));
        }

        if (desiredDelta <= 0) {
            clearAlign();
            return;
        }

        alignActive = true;
        alignAdKey = key;
        alignSteps = 1;
        alignTargetY = targetY;
        alignListTop = post.listTop;
        alignListBottom = post.listBottom;
        alignDeadline = System.currentTimeMillis() + POST_ALIGN_TIMEOUT_MS;
        lastAdHeaderTopBeforeScroll = post.headerRect.top;

        performControlledScroll(desiredDelta, post.listTop, post.listBottom, m, true);
    }

    /**
     * Runs right after a controlled post scroll settles.
     * Ensures the next post's row_feed_profile_header lands flush at alignTargetY (±tolerance),
     * even if the ad was taller than one drag or slight scroll variance occurred.
     *
     * @return true if another scroll/alignment gesture was dispatched (or still waiting).
     */
    private boolean continuePostAlignment(AccessibilityNodeInfo root, DisplayMetrics m) {
        int tolerance = Math.max(12, Math.round(6 * m.density));
        List<AccessibilityNodeInfo> headers = collectVisibleHeaders(root, m);
        if (headers.isEmpty()) {
            // Very tall ad still filling the viewport — scroll down another step to reveal next header
            alignSteps++;
            int step = Math.round((alignListBottom - alignListTop) * 0.72f);
            performControlledScroll(step, alignListTop, alignListBottom, m, true);
            return true;
        }

        AccessibilityNodeInfo targetHeader = null;
        for (AccessibilityNodeInfo h : headers) {
            Rect hr = new Rect();
            h.getBoundsInScreen(hr);
            if (isHeaderAd(h, m)) {
                String name = extractPostUsername(h);
                String k = "post:" + name;
                // Same ad still partially visible on screen -> skip past it!
                if (k.equals(alignAdKey) || (hr.top <= alignTargetY + Math.round(m.heightPixels * 0.35f))) {
                    continue;
                }
            }
            // Prefer the first header near or below the top edge (not a previous post peeking far above)
            if (hr.bottom > alignTargetY + 4) {
                targetHeader = h;
                break;
            }
        }

        if (targetHeader == null) {
            // Only the ad header (no next post bound yet) — scroll down further to bring next post into view
            alignSteps++;
            int step = Math.round((alignListBottom - alignListTop) * 0.70f);
            performControlledScroll(step, alignListTop, alignListBottom, m, true);
            return true;
        }

        // If the chosen header is a NEW ad right at the top, finish aligning only if far from top;
        // otherwise hand it straight to the normal skip detector (after marking the previous ad skipped).
        if (isHeaderAd(targetHeader, m)) {
            Rect tr = new Rect();
            targetHeader.getBoundsInScreen(tr);
            if (tr.top <= alignListTop + Math.round((alignListBottom - alignListTop) * 0.46f)) {
                if (alignAdKey != null) markSkipped(alignAdKey);
                clearAlign();
                return false;
            }
        }

        Rect tr = new Rect();
        targetHeader.getBoundsInScreen(tr);

        // If a "Suggested reels" carousel sits above targetHeader, align right above it instead
        AccessibilityNodeInfo listNode = findFeedListNode(root, m);
        int minSuggest = alignTargetY - Math.round(m.heightPixels * 0.14f);
        int suggestedTop = findSuggestedReelsTop(listNode != null ? listNode : root, m,
            minSuggest, tr.top);
        int alignEdgeTop = (suggestedTop != Integer.MIN_VALUE) ? suggestedTop : tr.top;
        int delta = alignEdgeTop - alignTargetY;

        if (Math.abs(delta) <= tolerance) {
            Log.d(TAG, "Aligned cleanly! delta=" + delta + "px in " + alignSteps + " step(s)"
                + (suggestedTop != Integer.MIN_VALUE ? " (suggested reels)" : ""));
            if (alignAdKey != null) markSkipped(alignAdKey);
            clearActive();
            clearAlign();
            return false;
        }

        // Avoid fighting the user if the header jumped wildly away (e.g. manual scroll)
        int maxNudgeDown = Math.round(m.heightPixels * 0.14f);
        if (delta < 0 && -delta > maxNudgeDown) {
            if (alignAdKey != null) markSkipped(alignAdKey);
            clearActive();
            clearAlign();
            return false;
        }

        // Avoid triggering pull-to-refresh if we're already at the very top
        if (delta > 0 && lastAdHeaderTopBeforeScroll != Integer.MIN_VALUE
                && Math.abs(tr.top - lastAdHeaderTopBeforeScroll) < 12 && alignSteps > 2) {
            if (alignAdKey != null) markSkipped(alignAdKey);
            clearActive();
            clearAlign();
            return false;
        }

        // Check if scrolling down further would leave the next header cleanly aligned
        if (delta > 0 || (delta < 0 && -delta <= maxNudgeDown)) {
            alignSteps++;
            performControlledScroll(delta, alignListTop, alignListBottom, m, true);
            return true;
        }

        clearAlign();
        return false;
    }

    // -------------------------------------------------------------------------
    // Gesture Dispatch (Zero-Fling Precision Drag + Fast Reels/Stories Flings)
    // -------------------------------------------------------------------------
    private void swipeReel(DisplayMetrics m, int variant) {
        // Primary stays clear of right-side UFI buttons; retry uses a slightly different lane and fuller drag
        float x = m.widthPixels * (variant == 0 ? 0.45f : 0.36f);
        float fromY = m.heightPixels * (variant == 0 ? 0.80f : 0.82f);
        float toY = m.heightPixels * (variant == 0 ? 0.16f : 0.12f);
        long dur = variant == 0 ? 150L : 190L;
        Path p = new Path();
        p.moveTo(x, fromY);
        p.lineTo(x, toY);
        dispatchTrackedGesture(new GestureDescription.StrokeDescription(p, 0, dur), REEL_SETTLE_MS);
    }

    private void swipeStory(DisplayMetrics m, int variant) {
        // Stay safely inside Motorola/Android side back-gesture zones (0..7% and 93..100%).
        // Primary lane (28%) avoids top header AND DPA catalog grids; retry lane (60%) clears stickers.
        float y = m.heightPixels * (variant == 0 ? 0.28f : 0.60f);
        float fromX = m.widthPixels * (variant == 0 ? 0.80f : 0.82f);
        float toX = m.widthPixels * 0.14f;
        long dur = variant == 0 ? 160L : 200L;
        Path p = new Path();
        p.moveTo(fromX, y);
        p.lineTo(toX, y);
        dispatchTrackedGesture(new GestureDescription.StrokeDescription(p, 0, dur), STORY_SETTLE_MS);
    }

    /**
     * Scrolls vertically by exact signed pixel delta (+delta moves content UP / scrolls down;
     * -delta moves content DOWN / nudges back down). Uses continueStroke hold to kill fling momentum.
     */
    private void performControlledScroll(int signedDeltaPx, int listTop, int listBottom,
                                         DisplayMetrics m, final boolean keepAligning) {
        if (signedDeltaPx == 0) {
            if (keepAligning) scheduleCheck(POST_SETTLE_MS);
            return;
        }

        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        float x = m.widthPixels * 0.48f;
        // Stay safely above floating bottom tab bar (~9% of screen height) and below status bar
        float safeTop = Math.max(listTop + Math.round(28 * m.density), m.heightPixels * 0.08f);
        float safeBottom = Math.min(listBottom - Math.round(54 * m.density), m.heightPixels * 0.875f);
        float maxDrag = Math.max(200f, safeBottom - safeTop);

        boolean scrollDown = signedDeltaPx > 0;
        float mag = Math.min(Math.abs(signedDeltaPx) + slop, maxDrag);
        float startY;
        float endY;
        if (scrollDown) {
            startY = safeBottom;
            endY = startY - mag;
        } else {
            // Pull content downward gently (nudge back) from upper-mid area
            startY = safeTop + Math.round(40 * m.density);
            endY = Math.min(safeBottom, startY + mag);
        }

        long dragMs = Math.max(120L, Math.min(280L, (long) (100 + mag / 10.0f)));
        long holdMs = 95L;

        Path p = new Path();
        p.moveTo(x, startY);
        p.lineTo(x, endY);

        if (Build.VERSION.SDK_INT >= 26) {
            final GestureDescription.StrokeDescription drag =
                new GestureDescription.StrokeDescription(p, 0, dragMs, true);
            Path hold = new Path();
            hold.moveTo(x, endY);
            hold.lineTo(x, endY + (scrollDown ? 0.5f : -0.5f));
            final GestureDescription.StrokeDescription stop =
                drag.continueStroke(hold, 0, holdMs, false);

            gestureInFlight = true;
            boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(drag).build(),
                new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription g) {
                        boolean ok2 = dispatchGesture(
                            new GestureDescription.Builder().addStroke(stop).build(),
                            new GestureResultCallback() {
                                @Override public void onCompleted(GestureDescription g2) {
                                    gestureInFlight = false;
                                    activeCompletedSwipes++;
                                    scheduleCheck(keepAligning ? POST_SETTLE_MS : 200);
                                }

                                @Override public void onCancelled(GestureDescription g2) {
                                    gestureInFlight = false;
                                    clearAlign();
                                    activeRejects++;
                                    // Cancelled during hold (user may have grabbed the screen) — verify gently
                                    scheduleCheck(CANCEL_RETRY_MS);
                                }
                            }, null);
                        if (!ok2) {
                            gestureInFlight = false;
                            clearAlign();
                            activeRejects++;
                            scheduleCheck(REJECT_RETRY_MS);
                        }
                    }

                    @Override public void onCancelled(GestureDescription g) {
                        gestureInFlight = false;
                        clearAlign();
                        activeRejects++;
                        scheduleCheck(CANCEL_RETRY_MS);
                    }
                }, null);
            if (!ok) {
                gestureInFlight = false;
                clearAlign();
                activeRejects++;
                scheduleCheck(REJECT_RETRY_MS);
            }
        } else {
            dispatchTrackedGesture(
                new GestureDescription.StrokeDescription(p, 0, Math.max(360L, dragMs + 220L)),
                keepAligning ? 180L : 300L);
        }
    }

    private void dispatchTrackedGesture(GestureDescription.StrokeDescription stroke, final long settleMs) {
        gestureInFlight = true;
        boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(),
            new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription g) {
                    gestureInFlight = false;
                    activeCompletedSwipes++;
                    activeVerifyAt = Math.max(activeVerifyAt, System.currentTimeMillis() + settleMs);
                    scheduleCheck(settleMs);
                }

                @Override public void onCancelled(GestureDescription g) {
                    gestureInFlight = false;
                    activeRejects++;
                    // Gesture was cancelled (system busy or user touching screen) — retry only after brief pause
                    Log.d(TAG, "Gesture cancelled for " + activeKey + " (reject #" + activeRejects + ")");
                    scheduleCheck(CANCEL_RETRY_MS);
                }
            }, null);
        if (!ok) {
            gestureInFlight = false;
            activeRejects++;
            Log.d(TAG, "Gesture rejected for " + activeKey + " (reject #" + activeRejects + ")");
            scheduleCheck(REJECT_RETRY_MS);
        }
    }

    // -------------------------------------------------------------------------
    // Node Lookup Helpers
    // -------------------------------------------------------------------------
    private AccessibilityNodeInfo findCenteredById(AccessibilityNodeInfo root, String shortId,
                                                   DisplayMetrics m, boolean mustBeLarge) {
        List<AccessibilityNodeInfo> list = root.findAccessibilityNodeInfosByViewId(ID_PREFIX + shortId);
        if (list == null || list.isEmpty()) return null;
        Rect r = new Rect();
        for (AccessibilityNodeInfo n : list) {
            if (n == null || !n.isVisibleToUser()) continue;
            n.getBoundsInScreen(r);
            if (!isCenteredOnScreen(r, m)) continue;
            if (mustBeLarge && r.height() <= m.heightPixels * 0.7f) continue;
            return n;
        }
        return null;
    }

    private AccessibilityNodeInfo findFirstById(AccessibilityNodeInfo parent, String shortId, int depth) {
        if (parent == null || depth > 8) return null;
        String id = parent.getViewIdResourceName();
        if (id != null && id.endsWith("/" + shortId)) return parent;
        for (int i = 0; i < parent.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findFirstById(parent.getChild(i), shortId, depth + 1);
            if (hit != null) return hit;
        }
        return null;
    }

    private boolean hasAdLabel(AccessibilityNodeInfo n, DisplayMetrics m, String skipId, int depth) {
        return hasAdLabelSkipping(n, m, skipId, null, depth);
    }

    private boolean hasAdLabelSkipping(AccessibilityNodeInfo n, DisplayMetrics m,
                                       String skipId1, String skipId2, int depth) {
        if (n == null || depth > 14) return false;
        String id = n.getViewIdResourceName();
        if (id != null) {
            if (skipId1 != null && id.endsWith("/" + skipId1)) return false;
            if (skipId2 != null && id.endsWith("/" + skipId2)) return false;
        }
        if (n.isVisibleToUser() && (matchesAd(n.getText()) || matchesAd(n.getContentDescription()))) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (isCenteredOnScreen(r, m)) return true;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (hasAdLabelSkipping(n.getChild(i), m, skipId1, skipId2, depth + 1)) return true;
        }
        return false;
    }

    private String findFallbackName(AccessibilityNodeInfo n, DisplayMetrics m) {
        return findUsernameRec(n, 0);
    }

    private String findUsernameRec(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 8) return "";
        String v = safeText(n);
        if (!v.isEmpty() && USERNAME.matcher(v).matches() && !matchesAd(v) && v.matches(".*[a-z].*")) {
            return v;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            String f = findUsernameRec(n.getChild(i), depth + 1);
            if (!f.isEmpty()) return f;
        }
        return "";
    }

    private boolean hasExactAdBadge(AccessibilityNodeInfo n, DisplayMetrics m, int depth) {
        return hasExactAdBadgeSkipping(n, m, null, null, depth);
    }

    private boolean hasExactAdBadgeSkipping(AccessibilityNodeInfo n, DisplayMetrics m,
                                            String skipId1, String skipId2, int depth) {
        if (n == null || depth > 14) return false;
        String id = n.getViewIdResourceName();
        if (id != null) {
            if (skipId1 != null && id.endsWith("/" + skipId1)) return false;
            if (skipId2 != null && id.endsWith("/" + skipId2)) return false;
        }
        if (n.isVisibleToUser() && (matchesExactAd(n.getText()) || matchesExactAd(n.getContentDescription()))) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (isCenteredOnScreen(r, m)) return true;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (hasExactAdBadgeSkipping(n.getChild(i), m, skipId1, skipId2, depth + 1)) return true;
        }
        return false;
    }

    private boolean matchesExactAd(CharSequence s) {
        if (s == null) return false;
        String t = s.toString().trim();
        return !t.isEmpty() && t.length() <= 16 && EXACT_AD.matcher(t).matches();
    }

    private boolean matchesAd(CharSequence s) {
        return s != null && s.length() > 0 && s.length() <= MAX_LABEL && AD.matcher(s).find();
    }

    private String safeText(AccessibilityNodeInfo n) {
        if (n == null) return "";
        CharSequence t = n.getText();
        if (t == null) return "";
        return t.toString().replace('\u00a0', ' ').trim();
    }

    private boolean isCenteredOnScreen(Rect r, DisplayMetrics m) {
        return r.width() > 0 && r.height() > 0
            && r.centerX() > 0 && r.centerX() < m.widthPixels
            && r.bottom > 0 && r.top < m.heightPixels;
    }

    private DisplayMetrics getScreenMetrics() {
        DisplayMetrics base = getResources().getDisplayMetrics();
        DisplayMetrics out = new DisplayMetrics();
        out.setTo(base);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Rect b = wm.getCurrentWindowMetrics().getBounds();
                if (b.width() > 0 && b.height() > 0) {
                    out.widthPixels = b.width();
                    out.heightPixels = b.height();
                }
            }
        }
        return out;
    }

    private int getStatusBarFallback(DisplayMetrics m) {
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) return getResources().getDimensionPixelSize(resId);
        return Math.round(24 * m.density);
    }

    @Override public void onInterrupt() {
        handler.removeCallbacksAndMessages(null);
        pending = false;
        gestureInFlight = false;
        clearAlign();
    }

    private static volatile AdService instance;

    public static boolean disableService() {
        AdService s = instance;
        if (s != null) {
            s.disableSelf();
            return true;
        }
        return false;
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
