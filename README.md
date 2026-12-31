# Instagram Ad Skipper (Ad Scroller)

Lightweight, no-root Android utility that automatically detects and skips sponsored ads across Instagram Reels, Feed posts, and Stories using Android `AccessibilityService`.

## Features

- **Reels ad skipper:** Detects standalone `Ad` and `Sponsored` badges inside the active Reels viewer (`clips_ufi_component`, `clips_single_image_ads_media_content`) while ignoring captions, usernames, and audio titles.
- **Feed post ad skipper with header alignment:** Detects sponsored feed posts via `row_feed_profile_header` / `secondary_label`, skips with a zero-fling hold-stop gesture (`continueStroke`), and aligns the next post header flush below the status bar with bidirectional micro-alignment.
- **Stories ad skipper:** Detects sponsored story overlays (`reel_item_sponsored_label_footer_pill`, `reel_viewer_sponsored_timestamp`, DPA catalog ads) strictly on the centered page, avoiding offscreen preloaded stories.
- **Scroll-back memory:** Tracks already-skipped ads in a bounded session map (up to 150 entries, 30-minute TTL) so scrolling back lets you view a skipped ad without auto-skipping it again. Reels include a short caption fingerprint.
- **Retry without double-swiping:** Retries rejected or cancelled gestures cleanly with an alternate swipe lane for ignored swipes, gated behind transition verification timers so slow animations do not double-swipe.
- **Peek guard:** Leaves the current feed post undisturbed when an ad header is barely peeking behind the bottom navigation bar.
- **Privacy:** Runs strictly locally on Android. Zero internet permission, zero analytics, zero external servers, scoped exclusively to `com.instagram.android`.
- **Minimal UI and adaptive icon:** Service status indicator, in-app **Turn off Ad Scroller** button (`disableSelf()`), auto-align toggle, fallback scroll length slider, about dialog with version and developer links, and monochrome themed vector icon (API 24+).

## Download

Get the latest pre-built APK from the [Releases](../../releases/latest) page.

## Installation

1. Download `AdScroller-v1.3.3.apk` from Releases.
2. Install the APK on Android 7.0+ (API 24 or higher).
3. Open **Ad Scroller** and tap **Open Accessibility settings**.
4. Enable **Ad Scroller**.
   - On Android 13+ sideloaded installs, if the toggle shows *Restricted setting*, open **App info > menu (3 dots) > Allow restricted settings**, then return and enable it.
5. Open Instagram.

> **Note:** Payment apps such as Google Pay may block UPI transactions while any sideloaded Accessibility service is enabled. Turn Ad Scroller off in Accessibility settings before completing payments, then turn it back on when finished.

## Build from Source

No Gradle wrapper is required. Build using Android SDK tools (`aapt2`, `javac`, `d8`, `zipalign`, `apksigner`) with `platforms/android-34/android.jar` and `build-tools/34.0.0`:

```bash
# 1. Compile and link resources
aapt2 compile --dir source/res -o build/resources.zip
aapt2 link -o build/unaligned.apk -I android.jar --manifest source/AndroidManifest.xml --java build/gen build/resources.zip

# 2. Compile Java (target 8)
javac -source 8 -target 8 -bootclasspath android.jar -classpath android.jar -d build/obj build/gen/com/ab/adscroller/R.java source/src/com/ab/adscroller/MainActivity.java source/src/com/ab/adscroller/AdService.java

# 3. Convert to DEX
d8 --min-api 24 --lib android.jar --output build/dex build/obj/com/ab/adscroller/*.class

# 4. Package, align, and sign with your own keystore
cp build/unaligned.apk build/with_dex.apk
jar uf build/with_dex.apk -C build/dex classes.dex
zipalign -f 4 build/with_dex.apk build/aligned.apk
apksigner sign --ks your.keystore --out AdScroller.apk build/aligned.apk
```

## Permissions

- `BIND_ACCESSIBILITY_SERVICE` (Android system binding only)
- `canRetrieveWindowContent="true"` (reads UI hierarchy inside `com.instagram.android` only)
- `canPerformGestures="true"` (dispatches vertical/horizontal swipe gestures to skip ads)
- No `INTERNET` permission.

## Compatibility

- Tested on Android 16 (`1200x2670`, 450 dpi) with Instagram `460.0.0.45.74`.
- `minSdkVersion`: 24 (Android 7.0)
- `targetSdkVersion`: 34 (Android 14)

Instagram UI view IDs can change across app updates. Fallback text checks remain in place for header, footer, and Reels badge layouts.

## Project Structure

- `source/AndroidManifest.xml`: Package metadata, launcher activity, and AccessibilityService declaration
- `source/src/com/ab/adscroller/AdService.java`: Detection engine, gesture controller, header alignment, retry logic, and session scroll-back allowlist
- `source/src/com/ab/adscroller/MainActivity.java`: Settings UI (service status, auto-align switch, fallback scroll slider)
- `source/res/xml/service.xml`: Accessibility service configuration scoped to `com.instagram.android`
- `source/res/drawable/` and `source/res/mipmap-anydpi*/`: Adaptive and monochrome vector launcher icons
