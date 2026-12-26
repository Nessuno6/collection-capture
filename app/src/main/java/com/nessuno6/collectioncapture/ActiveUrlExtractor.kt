package com.nessuno6.collectioncapture

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

data class ExtractedPageContext(
    val url: String = "",
    val mediaTitle: String = "",
    val mediaChannel: String = "",
)

/**
 * Inspects the active foreground app's accessibility hierarchy right when capturing a screenshot
 * to extract the active web URL (browsers, Custom Tabs, WebViews) or active YouTube / Reddit context.
 */
object ActiveUrlExtractor {

    private val BROWSER_URL_BAR_IDS = listOf(
        "url_bar",
        "location_bar_edit_text",
        "mozac_browser_toolbar_url_view",
        "omnibox_text_input",
        "url_field",
        "address_bar",
        "addressbar_url",
        "url_edit_text",
        "search_box_text",
        "location_bar",
        "toolbar_url",
        "url",
    )

    private val YOUTUBE_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "app.rvx.android.youtube",
        "com.vanced.android.youtube",
        "org.schabi.newpipe",
        "app.libre.tube",
    )

    private val REDDIT_PACKAGES = setOf(
        "com.reddit.frontpage",
        "ml.docilealligator.infinityforreddit",
        "com.rubenmayayo.reddit",
        "com.laurencedawson.reddit_sync",
    )

    private val FULL_URL_REGEX = Regex("""https?://[^\s<>"')\]]+""", RegexOption.IGNORE_CASE)
    private val BARE_DOMAIN_REGEX = Regex(
        """^(?:www\.)?[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+(?:/[^\s<>"')\]]*)?$""",
    )

    fun extract(service: AccessibilityService, foregroundPkg: String): ExtractedPageContext {
        val roots = collectCandidateRoots(service, foregroundPkg)
        if (roots.isEmpty()) return ExtractedPageContext()

        var urlFromAddressBar = ""
        var urlFromAnyText = ""
        var ytTitle = ""
        var ytChannel = ""
        var redditSub = ""
        var redditPostTitle = ""

        val isYouTube = foregroundPkg in YOUTUBE_PACKAGES || foregroundPkg.contains("youtube", ignoreCase = true)
        val isReddit = foregroundPkg in REDDIT_PACKAGES || foregroundPkg.contains("reddit", ignoreCase = true)

        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < MAX_NODES) {
                val node = queue.removeFirst()
                visited++

                val resId = node.viewIdResourceName.orEmpty().substringAfterLast('/').lowercase()
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()

                if (urlFromAddressBar.isBlank() && isAddressBarId(resId)) {
                    val candidate = normalizeBrowserUrl(text.ifBlank { desc })
                    if (candidate.isNotBlank()) {
                        urlFromAddressBar = candidate
                    }
                }

                if (urlFromAnyText.isBlank()) {
                    val direct = extractDirectUrl(text).ifBlank { extractDirectUrl(desc) }
                    if (direct.isNotBlank()) {
                        urlFromAnyText = direct
                    }
                }

                if (isYouTube) {
                    if (ytTitle.isBlank() &&
                        text.length in 6..180 &&
                        (resId.contains("title") || resId.contains("video_title") || resId.contains("watch_title")) &&
                        !resId.contains("channel") &&
                        !resId.contains("toolbar")
                    ) {
                        ytTitle = text
                    }
                    if (ytChannel.isBlank() &&
                        text.length in 2..80 &&
                        (resId.contains("channel_name") || resId.contains("owner") || resId.contains("author"))
                    ) {
                        ytChannel = text
                    }
                }

                if (isReddit) {
                    if (redditSub.isBlank()) {
                        val subMatch = Regex("""\br/[A-Za-z0-9_]{2,32}\b""").find(text)
                            ?: Regex("""\br/[A-Za-z0-9_]{2,32}\b""").find(desc)
                        if (subMatch != null) redditSub = subMatch.value
                    }
                    if (redditPostTitle.isBlank() &&
                        text.length in 10..200 &&
                        (resId.contains("title") || resId.contains("post_title"))
                    ) {
                        redditPostTitle = text
                    }
                }

                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
            if (urlFromAddressBar.isNotBlank()) break
        }

        val resolvedUrl = urlFromAddressBar.ifBlank { urlFromAnyText }
        val resolvedTitle = when {
            isYouTube -> ytTitle
            isReddit -> redditPostTitle
            else -> ""
        }
        val resolvedChannel = when {
            isYouTube -> ytChannel
            isReddit -> redditSub
            else -> ""
        }

        return ExtractedPageContext(
            url = resolvedUrl,
            mediaTitle = resolvedTitle,
            mediaChannel = resolvedChannel,
        )
    }

    private fun collectCandidateRoots(
        service: AccessibilityService,
        foregroundPkg: String,
    ): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        runCatching {
            service.rootInActiveWindow?.let { root ->
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg != service.packageName && pkg != "com.android.systemui") {
                    result.add(root)
                }
            }
        }
        runCatching {
            val windows = service.windows.orEmpty()
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = w.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == service.packageName || pkg == "com.android.systemui") continue
                if (foregroundPkg.isNotBlank() && pkg == foregroundPkg) {
                    result.add(0, root)
                } else {
                    result.add(root)
                }
            }
        }
        return result.distinct()
    }

    internal fun isAddressBarId(shortResId: String): Boolean {
        if (shortResId.isBlank()) return false
        return BROWSER_URL_BAR_IDS.any { shortResId == it || shortResId.endsWith("_$it") || shortResId.contains("url_bar") }
    }

    internal fun extractDirectUrl(raw: String): String {
        if (raw.isBlank()) return ""
        val match = FULL_URL_REGEX.find(raw)?.value ?: return ""
        return match.trimEnd('.', ',', ';', ')', ']', '}')
    }

    internal fun normalizeBrowserUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank() || trimmed.contains(' ')) return ""
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("about:") || trimmed.startsWith("chrome://") || trimmed.startsWith("content://")) {
            return ""
        }
        if (BARE_DOMAIN_REGEX.matches(trimmed)) {
            return "https://$trimmed"
        }
        return ""
    }

    private const val MAX_NODES = 350
}
