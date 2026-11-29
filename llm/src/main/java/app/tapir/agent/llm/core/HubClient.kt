package app.tapir.agent.llm.core

/**
 * The two kinds of small Hugging Face requests the "add from repository" action makes: the
 * public model-info listing and, for the reasoning controls, the repository's chat template.
 * Blocking; only called from a user's add action. No tokens: a gated repository is reported.
 */
class HubClient(private val http: SafeHttp) {

    fun listing(address: HubAddress): LlmResult<HubListing> {
        val ex = when (val r = http.get(Hub.infoUrl(address), mapOf("Accept" to "application/json"))) {
            is LlmResult.Ok -> r.value
            is LlmResult.Err -> return r
        }
        ex.use {
            val code = it.response.code
            Hub.statusFailure(code, it.response.header("X-Error-Code"))?.let { kind -> return err(kind, code) }
            val declared = it.response.header("Content-Length")?.trim()?.toLongOrNull()
            if (declared != null && declared > Hub.MAX_LISTING_BYTES) return err(FailureKind.TOO_LARGE)
            val body = try {
                SafeHttp.readCapped(it.response.body, Hub.MAX_LISTING_BYTES)
            } catch (e: LlmFailureException) {
                return err(e.failure)
            } catch (_: java.net.SocketTimeoutException) {
                return err(FailureKind.TIMEOUT)
            } catch (_: java.io.IOException) {
                return err(FailureKind.NETWORK_LOST)
            }
            val text = Utf8.decodeStrict(body, 0, body.size) ?: return err(FailureKind.SERVER_ERROR)
            val listing = Hub.parseListing(address.repo, text)
            if (listing is LlmResult.Ok && listing.value.gated) return err(FailureKind.GATED)
            return listing
        }
    }

    /**
     * The repository's chat template at [listing]'s commit: chat_template.jinja, else the
     * "chat_template" of tokenizer_config.json. Null when the repository has neither. This is a
     * provisional source; the template inside the downloaded file replaces it.
     */
    fun repoTemplate(listing: HubListing): LlmResult<String?> {
        if (listing.hasChatTemplateFile) {
            when (val r = fetchText(listing, Hub.CHAT_TEMPLATE_FILE, Hub.MAX_TEMPLATE_FILE_BYTES)) {
                is LlmResult.Ok -> if (r.value != null) return ok(r.value.takeIf { it.length <= TemplateInspector.MAX_TEMPLATE_CHARS })
                is LlmResult.Err -> return r
            }
        }
        if (listing.hasTokenizerConfig) {
            return when (val r = fetchText(listing, Hub.TOKENIZER_CONFIG_FILE, Hub.MAX_TOKENIZER_CONFIG_BYTES)) {
                is LlmResult.Ok -> ok(r.value?.let { Hub.chatTemplateFromTokenizerConfig(it) })
                is LlmResult.Err -> r
            }
        }
        return ok(null)
    }

    private fun fetchText(listing: HubListing, path: String, max: Int): LlmResult<String?> {
        val url = Hub.fileUrl(listing.repo, listing.commit, path)
        return when (val r = http.getSmall(url, max)) {
            is LlmResult.Ok -> {
                val (code, bytes) = r.value
                when {
                    code in 200..299 -> ok(Utf8.decodeStrict(bytes, 0, bytes.size))
                    code == 404 -> ok(null)
                    else -> err(Hub.statusFailure(code, null) ?: FailureKind.SERVER_ERROR, code)
                }
            }
            is LlmResult.Err -> r
        }
    }
}
