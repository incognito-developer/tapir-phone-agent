package app.tapir.agent.legal

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import app.tapir.agent.BuildConfig
import java.net.URI
import java.net.URISyntaxException

/** Which published page. */
enum class LegalPage { PRIVACY_POLICY, TERMS }

/**
 * The web addresses of the published terms of use and privacy policy (store/links.properties,
 * built in as BuildConfig fields). Opened in the browser, never inside the app. Pure apart from
 * [open].
 */
object LegalLinks {
    /**
     * The address for [page] in [language] (the app's language, e.g. "ko"): Korean uses the
     * Korean page; any other language the English page, falling back to the Korean one while the
     * English address is not set. Null when no usable address is set.
     */
    fun address(page: LegalPage, language: String, addresses: Addresses = Addresses.BUILT_IN): String? {
        val (ko, en) = when (page) {
            LegalPage.PRIVACY_POLICY -> addresses.privacyKo to addresses.privacyEn
            LegalPage.TERMS -> addresses.termsKo to addresses.termsEn
        }
        return pick(language, ko, en)
    }

    fun pick(language: String, ko: String, en: String): String? {
        val korean = ko.trim().takeIf(::usable)
        val english = en.trim().takeIf(::usable)
        return if (language.equals("ko", ignoreCase = true)) korean else english ?: korean
    }

    /** Only an https:// address with a host counts; anything else counts as not set. */
    fun usable(address: String): Boolean = try {
        val uri = URI(address.trim())
        uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty()
    } catch (e: URISyntaxException) {
        false
    }

    /** Opens [address] in the browser (a plain ACTION_VIEW); false when nothing can open it. */
    fun open(context: Context, address: String): Boolean {
        if (!usable(address)) return false
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
            true
        } catch (e: ActivityNotFoundException) {
            Log.w("TapirLegal", "no app opens web addresses")
            false
        }
    }

    data class Addresses(val privacyKo: String, val privacyEn: String, val termsKo: String, val termsEn: String) {
        companion object {
            val BUILT_IN = Addresses(
                privacyKo = BuildConfig.PRIVACY_POLICY_URL_KO,
                privacyEn = BuildConfig.PRIVACY_POLICY_URL_EN,
                termsKo = BuildConfig.TERMS_URL_KO,
                termsEn = BuildConfig.TERMS_URL_EN,
            )
        }
    }
}
