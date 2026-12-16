package com.newoether.agora.tool

import android.content.Context
import com.newoether.agora.api.ToolDefinition
import com.newoether.agora.api.ToolFunction
import com.newoether.agora.api.ToolParameters
import com.newoether.agora.api.ToolProperty
import com.newoether.agora.viewmodel.GenerationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Built-in agent browser tools, available to every provider/model Agora supports
 * (OpenAI, Google and Anthropic tool formats all route through [ToolProvider]).
 *
 * Gated by the same session switch as web search (the WEB tool group), so enabling
 * "Web Search" in a conversation also enables the browser. One persistent WebView
 * (see [BrowserController]) keeps cookies/session across calls and models.
 *
 * Tool results return an indexed snapshot of interactive elements so weaker models
 * can act by number instead of guessing CSS selectors.
 */
class BrowserToolProvider(private val context: Context) : ToolProvider {

    private val appContext: Context = context.applicationContext
    private val imageStore by lazy { ToolImageStore(appContext) }

    override fun handles(name: String): Boolean =
        BuiltInToolNames.canonical(name) in TOOL_NAMES

    override fun definitions(ctx: GenerationContext): List<ToolDefinition> {
        if (!ctx.webSearchEnabled) return emptyList()
        val downloadsEnabled = BrowserDownloadsPref.isEnabled(appContext)
        val all = listOf(
            tool(
                "browser_open",
                "Open a URL in the built-in browser and return the page: its text plus a numbered " +
                    "list of interactive elements (links, buttons, fields). The browser keeps its " +
                    "session/cookies between calls, like a real browser tab. Start here, then act " +
                    "on elements by their [index] with browser_click / browser_type.",
                mapOf(
                    "url" to ToolProperty(
                        "string",
                        "Full URL (https://…), a bare domain, or search words.",
                    ),
                ),
                required = listOf("url"),
            ),
            tool(
                "browser_snapshot",
                "Re-read the current browser page: URL, title, numbered interactive elements and " +
                    "visible text. Call this after anything that may have changed the page, and " +
                    "before clicking if you are unsure of an element's index.",
                emptyMap(),
            ),
            tool(
                "browser_click",
                "Click an element on the current page, like a real user tap. Prefer index (the " +
                    "[number] from browser_snapshot); or give visible text (e.g. \"Sign in\"), or a " +
                    "CSS selector. Returns the resulting page snapshot.",
                mapOf(
                    "index" to ToolProperty("integer", "Element index from browser_snapshot."),
                    "text" to ToolProperty("string", "Visible text of the link/button to click."),
                    "selector" to ToolProperty("string", "CSS selector of the element to click."),
                ),
            ),
            tool(
                "browser_type",
                "Type text into an input field or textarea on the current page. Give index (from " +
                    "browser_snapshot) or a CSS selector, plus the text. Set submit=true to press " +
                    "Enter / submit the form after typing (e.g. for search boxes). Returns the " +
                    "resulting page snapshot.",
                mapOf(
                    "index" to ToolProperty("integer", "Field index from browser_snapshot."),
                    "selector" to ToolProperty("string", "CSS selector of the field."),
                    "text" to ToolProperty("string", "Text to type into the field."),
                    "submit" to ToolProperty(
                        "boolean",
                        "Press Enter / submit the form after typing. Default false.",
                    ),
                ),
                required = listOf("text"),
            ),
            tool(
                "browser_scroll",
                "Scroll the current page. direction: down (default), up, top or bottom. " +
                    "Returns the page snapshot after scrolling; new elements may appear.",
                mapOf(
                    "direction" to ToolProperty("string", "down, up, top or bottom."),
                    "amount" to ToolProperty("integer", "Pixels to scroll (default 800)."),
                ),
            ),
            tool(
                "browser_read",
                "Read the main readable text of the current page (article/body text, longer than " +
                    "the snapshot excerpt). Use for reading articles and documentation.",
                emptyMap(),
            ),
            tool(
                "browser_back",
                "Go back to the previous page in browser history. Returns the page snapshot.",
                emptyMap(),
            ),
            tool(
                "browser_forward",
                "Go forward in browser history. Returns the page snapshot.",
                emptyMap(),
            ),
            tool(
                "browser_reload",
                "Reload the current page. Returns the page snapshot.",
                emptyMap(),
            ),
            tool(
                "browser_wait",
                "Wait for the page to settle: either a number of seconds, or until a CSS selector " +
                    "appears (max ~20s). Use after clicks that load content slowly. Returns the " +
                    "page snapshot.",
                mapOf(
                    "seconds" to ToolProperty("integer", "Seconds to wait (1-30, default 2)."),
                    "selector" to ToolProperty("string", "CSS selector to wait for."),
                ),
            ),
            tool(
                "browser_fetch",
                "Fetch a URL and return its readable text and links WITHOUT navigating the " +
                    "browser (scraping). Uses the browser's cookies, so logged-in pages work. " +
                    "Use browser_open instead when you need to click/type on the page.",
                mapOf("url" to ToolProperty("string", "URL to fetch.")),
                required = listOf("url"),
            ),
            tool(
                "browser_download",
                "Download a file from a URL into the app's browser-download storage " +
                    "(200 MB total cap). Returns the saved file name, size and path. " +
                    "Downloads that would exceed the cap are rejected.",
                mapOf(
                    "url" to ToolProperty("string", "URL of the file to download."),
                    "filename" to ToolProperty("string", "Optional saved file name."),
                ),
                required = listOf("url"),
            ),
            tool(
                "browser_downloads",
                "List downloaded browser files with sizes and total storage used vs the 200 MB cap.",
                emptyMap(),
            ),
            tool(
                "browser_download_delete",
                "Delete a downloaded browser file by name to free storage.",
                mapOf("name" to ToolProperty("string", "File name from browser_downloads.")),
                required = listOf("name"),
            ),
            tool(
                "browser_fill_login",
                "Fill the user's saved login for the current site from the secure vault " +
                    "and optionally submit. The username/password are typed directly into " +
                    "the page; you never see them and must never ask the user to paste " +
                    "credentials into chat. Open the site's sign-in page first. If no " +
                    "login is saved, ask the user to add one in the browser vault or " +
                    "take over the browser themselves.",
                mapOf(
                    "site" to ToolProperty(
                        "string",
                        "Site the login belongs to (e.g. github.com). Optional; " +
                            "defaults to the current page's site.",
                    ),
                    "submit" to ToolProperty(
                        "boolean",
                        "Submit the sign-in form after filling. Default false.",
                    ),
                ),
            ),
            tool(
                "browser_show",
                "Show the browser to the user on screen so they can watch or take over " +
                    "(e.g. log in, solve a captcha, enter a code). The same page/session " +
                    "continues afterwards; call browser_snapshot when they are done.",
                emptyMap(),
            ),
            tool(
                "browser_screenshot",
                "Take a screenshot of the current browser viewport and return it as an image. " +
                    "Use when layout/visual state matters or text snapshot is unclear.",
                emptyMap(),
            ),
        )
        // Downloads are opt-in (default off): the model does not even see the tools.
        return if (downloadsEnabled) all else all.filter {
            it.function.name !in DOWNLOAD_TOOL_NAMES
        }
    }

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, ToolProperty>,
        required: List<String> = emptyList(),
    ): ToolDefinition = ToolDefinition(
        function = ToolFunction(
            name = name,
            description = description,
            parameters = ToolParameters(properties = properties, required = required),
        ),
    )

    override suspend fun execute(name: String, arguments: String, ctx: GenerationContext): String =
        executeOneShotResult(name, arguments, ctx).text

    override suspend fun executeOneShotResult(
        name: String,
        arguments: String,
        ctx: GenerationContext,
    ): ToolExecutionResult {
        val canonical = BuiltInToolNames.canonical(name)
        require(canonical in TOOL_NAMES) { "Unknown browser tool: $name" }
        if (BrowserController.userControl.value) {
            return error(
                "The user has taken over the browser and is controlling it " +
                    "themselves. Agent browser tools are paused until they hand " +
                    "control back. Tell the user you are waiting, then retry later.",
            )
        }
        if (canonical in DOWNLOAD_TOOL_NAMES &&
            !BrowserDownloadsPref.isEnabled(appContext)
        ) {
            return error(
                "Downloads are disabled by the user (Settings > Web Search > " +
                    "Browser downloads). Browsing, clicking and reading pages still work.",
            )
        }
        val args: JsonObject = runCatching {
            Json.parseToJsonElement(arguments.ifBlank { "{}" }).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))

        fun str(key: String): String? =
            args[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        fun int(key: String): Int? =
            args[key]?.jsonPrimitive?.intOrNull
                ?: args[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        fun bool(key: String): Boolean =
            args[key]?.jsonPrimitive?.booleanOrNull ?: false

        return try {
            when (canonical) {
                "browser_open" -> text(
                    BrowserController.open(
                        appContext,
                        str("url") ?: return error("browser_open needs a url."),
                    ),
                )
                "browser_snapshot" -> text(BrowserController.snapshot(appContext))
                "browser_click" -> text(
                    BrowserController.click(appContext, int("index"), str("text"), str("selector")),
                )
                "browser_type" -> text(
                    BrowserController.type(
                        appContext,
                        int("index"),
                        str("selector"),
                        str("text") ?: return error("browser_type needs text."),
                        bool("submit"),
                    ),
                )
                "browser_scroll" -> text(
                    BrowserController.scroll(
                        appContext,
                        str("direction") ?: "down",
                        int("amount"),
                    ),
                )
                "browser_read" -> text(BrowserController.readText(appContext))
                "browser_back" -> text(BrowserController.back(appContext))
                "browser_forward" -> text(BrowserController.forward(appContext))
                "browser_reload" -> text(BrowserController.reload(appContext))
                "browser_wait" -> text(
                    BrowserController.waitFor(appContext, int("seconds"), str("selector")),
                )
                "browser_fetch" -> text(
                    BrowserController.fetchText(
                        appContext,
                        str("url") ?: return error("browser_fetch needs a url."),
                    ),
                )
                "browser_download" -> text(
                    BrowserController.download(
                        appContext,
                        str("url") ?: return error("browser_download needs a url."),
                        str("filename"),
                    ),
                )
                "browser_downloads" -> text(BrowserController.listDownloads(appContext))
                "browser_download_delete" -> text(
                    BrowserController.deleteDownload(
                        appContext,
                        str("name") ?: return error("browser_download_delete needs a name."),
                    ),
                )
                "browser_fill_login" -> text(
                    BrowserController.fillLogin(appContext, str("site"), bool("submit")),
                )
                "browser_show" -> {
                    val intent = android.content.Intent(
                        appContext,
                        com.newoether.agora.BrowserActivity::class.java,
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(intent)
                    text("Browser shown to the user. They can take over now; " +
                        "call browser_snapshot later to see the result.")
                }
                "browser_screenshot" -> screenshot()
                else -> error("Unknown browser tool: $name")
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            error("Browser tool $canonical failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun screenshot(): ToolExecutionResult {
        val png = BrowserController.screenshotPng(appContext)
            ?: return error("Browser is not open yet. Call browser_open with a URL first.")
        val attachment = withContext(Dispatchers.IO) {
            imageStore.persistStream(png.inputStream(), "image/png", "browser")
        }
        return ToolExecutionResult(
            text = "Screenshot of ${BrowserController.currentUrl} " +
                "(${BrowserController.currentTitle}). The image follows.",
            images = listOf(attachment),
            transcribeImages = true,
        )
    }

    private fun text(value: String): ToolExecutionResult = ToolExecutionResult(text = value)

    private fun error(message: String): ToolExecutionResult =
        ToolExecutionResult(text = message, isError = true)

    override fun presentationMetadata(
        name: String,
        arguments: String?,
    ): ToolPresentationMetadata? = when (BuiltInToolNames.canonical(name)) {
        "browser_open" -> ToolPresentationMetadata("Open in browser")
        "browser_snapshot" -> ToolPresentationMetadata("Read page")
        "browser_click" -> ToolPresentationMetadata("Click")
        "browser_type" -> ToolPresentationMetadata("Type")
        "browser_scroll" -> ToolPresentationMetadata("Scroll")
        "browser_read" -> ToolPresentationMetadata("Read page text")
        "browser_back" -> ToolPresentationMetadata("Browser back")
        "browser_forward" -> ToolPresentationMetadata("Browser forward")
        "browser_reload" -> ToolPresentationMetadata("Reload page")
        "browser_wait" -> ToolPresentationMetadata("Wait")
        "browser_screenshot" -> ToolPresentationMetadata("Screenshot")
        "browser_show" -> ToolPresentationMetadata("Show browser")
        "browser_fill_login" -> ToolPresentationMetadata("Fill saved login")
        "browser_fetch" -> ToolPresentationMetadata("Fetch page")
        "browser_download" -> ToolPresentationMetadata("Download")
        "browser_downloads" -> ToolPresentationMetadata("Downloads")
        "browser_download_delete" -> ToolPresentationMetadata("Delete download")
        else -> null
    }

    companion object {
        val DOWNLOAD_TOOL_NAMES = setOf(
            "browser_download",
            "browser_downloads",
            "browser_download_delete",
        )
        val TOOL_NAMES = setOf(
            "browser_open",
            "browser_snapshot",
            "browser_click",
            "browser_type",
            "browser_scroll",
            "browser_read",
            "browser_back",
            "browser_forward",
            "browser_reload",
            "browser_wait",
            "browser_screenshot",
            "browser_show",
            "browser_fill_login",
            "browser_fetch",
            "browser_download",
            "browser_downloads",
            "browser_download_delete",
        )
    }
}
