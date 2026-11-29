package app.tapir.agent.brain

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import app.tapir.agent.hand.elements.DenyCategory
import app.tapir.agent.hand.elements.DenyList
import app.tapir.agent.pilot.AppLevel
import app.tapir.agent.pilot.AppPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Banking, payment, card, brokerage and crypto apps, which start [AppLevel.FORBIDDEN] until the
 * user decides otherwise: a built-in list of well-known Korean and global apps plus cautious
 * keywords in the app's name or package. A false match only means the app starts forbidden (the
 * user can change it). Pure (unit-tested).
 */
internal object FinancialApps {
    val KNOWN: Set<String> = setOf(
        // Korean banks
        "com.kbstar.kbbank", "com.kbstar.liivbank", "com.shinhan.sbanking", "com.wooribank.smart.npib",
        "com.kebhana.hanapush", "nh.smart.banking", "com.nonghyup.nhallonebank", "com.ibk.android.ionebank",
        "com.kakaobank.channel", "com.kbankwith.smartbank", "com.sc.danb.scbankapp", "kr.co.citibank.citimobile",
        "com.epost.psf.sdsi", "kr.co.busanbank.mbp", "com.dgb.mobile.banking", "kr.co.kfcc.mobilebank",
        "com.knb.psb", "com.kjbank.asb.pbanking",
        // Korean payments, cards, fintech
        "viva.republica.toss", "com.kakaopay.app", "com.nhnent.payapp", "com.samsung.android.spay",
        "com.samsung.android.samsungpay.gear", "com.naverfin.payapp", "com.hyundaicard.appcard",
        "com.shcard.smartpay", "com.kbcard.cxh.appcard", "com.lottecard.lcap", "com.wooricard.smartapp",
        "com.hanaskcard.paycla", "kvp.jjy.MispAndroid320", "com.bccard.bcpaybooc", "nh.smart.nhallonepay",
        // Korean securities and crypto
        "com.kiwoom.heromts", "com.samsungpop.android.mpop", "com.miraeasset.trade", "com.truefriend.neosmarta",
        "com.wooriwm.txsmart", "com.kbsec.mts.iplustar", "com.shinhaninvest.nsmts", "com.namuh.acecounter.android",
        "com.dunamu.exchange", "com.btckorea.bithumb", "com.coinone.android",
        // Global
        "com.paypal.android.p2pmobile", "com.venmo", "com.squareup.cash", "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa.user", "com.chase.sig.android", "com.wf.wellsfargomobile",
        "com.infonow.bofa", "com.citi.citimobile", "com.usaa.mobile.android.usaa", "com.robinhood.android",
        "com.coinbase.android", "com.binance.dev", "com.revolut.revolut", "com.transferwise.android",
        "com.klarna.android", "com.americanexpress.android.acctsvcs.us", "com.capitalone.mobile",
        "com.etrade.mobilepro.activity", "com.fidelity.android", "com.schwab.mobile", "piuk.blockchain.android",
        "io.metamask", "com.wallet.crypto.trustapp", "com.n26.android", "de.number26.android",
    )

    /** Whole words of a name or package segment that mean money. */
    private val WORDS = setOf(
        "bank", "banking", "pay", "wallet", "card", "cards", "securities", "invest", "investing", "stock", "stocks",
        "crypto", "brokerage", "trading",
    )

    /** Latin endings inside one word or package segment ("kakaopay", "appcard", "mybank"). */
    private val ENDINGS = listOf("bank", "banking", "pay", "card", "wallet")

    /** Korean: anywhere in the name ("우리은행", "토스뱅크", "미래에셋증권"). */
    private val KOREAN_ANYWHERE = listOf("은행", "뱅크", "뱅킹", "증권", "금융", "투자", "지갑", "코인")

    /** Korean: at the end of a word only, so "페이스북" (Facebook) does not match "페이". */
    private val KOREAN_ENDINGS = listOf("페이", "카드", "pay")

    fun isFinancial(packageName: String, label: String?): Boolean {
        if (packageName in KNOWN) return true
        val pkgParts = packageName.lowercase(Locale.ROOT).split('.', '_')
        if (pkgParts.any { part -> part in WORDS || part.contains("wallet") || part.contains("bank") || ENDINGS.any { part.endsWith(it) && part.length > it.length } }) {
            return true
        }
        val name = label?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (name.isEmpty()) return false
        if (KOREAN_ANYWHERE.any { name.contains(it) }) return true
        val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        return words.any { w ->
            w in WORDS || ENDINGS.any { w.endsWith(it) } || KOREAN_ENDINGS.any { w.endsWith(it) }
        }
    }
}

/** What [AndroidAppPolicy] needs from Android, so its rules are unit-tested. */
internal interface AppFacts {
    val ownPackage: String
    fun label(packageName: String): String?
    fun homePackages(): Set<String>
    fun deviceAdmins(): Set<String>
}

/** Where the user's levels are kept. */
internal interface LevelStore {
    fun all(): Map<String, AppLevel>
    fun set(packageName: String, level: AppLevel)
}

internal class MemoryLevelStore : LevelStore {
    private val m = HashMap<String, AppLevel>()
    override fun all(): Map<String, AppLevel> = HashMap(m)
    override fun set(packageName: String, level: AppLevel) {
        m[packageName] = level
    }
}

internal class PrefsLevelStore(context: Context) : LevelStore {
    private val prefs = context.applicationContext.getSharedPreferences("tapir_app_levels", Context.MODE_PRIVATE)

    override fun all(): Map<String, AppLevel> = prefs.all.mapNotNull { (k, v) ->
        AppLevel.entries.firstOrNull { it.name == v }?.let { k to it }
    }.toMap()

    override fun set(packageName: String, level: AppLevel) {
        prefs.edit().putString(packageName, level.name).apply()
    }
}

/**
 * Why an app starts [AppLevel.FORBIDDEN] (and what raising it lets the agent do). Pure.
 *
 * The catalog is the hand's list of system packages (no longer enforced by the hand or by direct
 * control as such: they follow the user's level like every other app).
 */
internal enum class Sensitivity { SYSTEM_SETTINGS, INSTALLS, SYSTEM, FINANCE }

internal object SensitiveApps {
    private val catalog = DenyList(DenyList.SYSTEM_RULES)

    /**
     * Installed system packages that have no launcher entry but that the user may want to set:
     * the permission controller and the package installer (both listed in the manifest's
     * `<queries>`, so their labels can be read).
     */
    val EXTRA_ROWS: List<String> = listOf(
        "com.google.android.permissioncontroller", "com.android.permissioncontroller",
        "com.samsung.android.permissioncontroller",
        "com.google.android.packageinstaller", "com.android.packageinstaller", "com.samsung.android.packageinstaller",
    )

    fun of(packageName: String, label: String?, deviceAdmins: Set<String>): Sensitivity? {
        val rule = catalog.match(packageName)
        return when {
            rule != null -> when (rule.category) {
                DenyCategory.SETTINGS, DenyCategory.SENSITIVE_HANDLER -> Sensitivity.SYSTEM_SETTINGS
                DenyCategory.PACKAGE_INSTALLER, DenyCategory.APP_STORE -> Sensitivity.INSTALLS
                else -> Sensitivity.SYSTEM
            }
            packageName in deviceAdmins -> Sensitivity.SYSTEM
            FinancialApps.isFinancial(packageName, label) -> Sensitivity.FINANCE
            else -> null
        }
    }
}

/**
 * The user's four app levels; the user decides for every app except Tapir itself. Defaults when
 * the user has not chosen: the home launcher allowed; system settings, installers and app stores,
 * the permission controller, accessibility, security, device-admin and account apps, system UI
 * and financial apps ([SensitiveApps]) forbidden; every other app "ask first".
 */
internal class AndroidAppPolicy(
    private val facts: AppFacts,
    private val store: LevelStore,
) : AppPolicy {
    private val _levels = MutableStateFlow(store.all())

    /** The levels the user chose (for the settings screen). */
    val chosen: StateFlow<Map<String, AppLevel>> = _levels.asStateFlow()

    override suspend fun level(packageName: String): AppLevel? =
        _levels.value[packageName] ?: AppLevel.ALLOWED.takeIf { packageName in facts.homePackages() }

    override suspend fun setLevel(packageName: String, level: AppLevel) = choose(packageName, level)

    override suspend fun isFinancial(packageName: String): Boolean = FinancialApps.isFinancial(packageName, facts.label(packageName))

    override suspend fun isSensitive(packageName: String): Boolean =
        sensitivity(packageName).let { it != null && it != Sensitivity.FINANCE }

    /**
     * Tapir itself (and any other Tapir build) is the only locked app: an agent operating Tapir's
     * own screens could approve its own confirmations or change its own permissions.
     */
    fun locked(packageName: String): Boolean =
        packageName == facts.ownPackage || packageName == DenyList.TAPIR_PREFIX || packageName.startsWith(DenyList.TAPIR_PREFIX + ".")

    /** Why the app starts forbidden; null for an ordinary app (and for Tapir, which is locked). */
    fun sensitivity(packageName: String, label: String? = facts.label(packageName)): Sensitivity? =
        if (locked(packageName)) null else SensitiveApps.of(packageName, label, facts.deviceAdmins())

    /** The level that applies now, as the agent and the settings screen see it. */
    fun effective(packageName: String, label: String? = null): AppLevel {
        if (locked(packageName)) return AppLevel.FORBIDDEN
        _levels.value[packageName]?.let { return it }
        if (packageName in facts.homePackages()) return AppLevel.ALLOWED
        return if (sensitivity(packageName, label ?: facts.label(packageName)) != null) AppLevel.FORBIDDEN else AppLevel.ASK_EVERY_TIME
    }

    /** True once the user picked a level for the app (its default no longer applies). */
    fun isChosen(packageName: String): Boolean = packageName in _levels.value

    /** [SensitiveApps.EXTRA_ROWS] that are installed, with their labels. */
    fun extraRows(): List<Pair<String, String>> =
        SensitiveApps.EXTRA_ROWS.mapNotNull { pkg -> facts.label(pkg)?.let { pkg to it } }

    fun choose(packageName: String, level: AppLevel) {
        if (locked(packageName)) return
        store.set(packageName, level)
        _levels.value = _levels.value + (packageName to level)
    }
}

/**
 * Android's answers, briefly cached: direct control asks the policy about every window it checks
 * (see TapirApp), so labels are kept and the home app and device admins are re-read at most every
 * few seconds. Thread-safe.
 */
internal class AndroidAppFacts(context: Context) : AppFacts {
    private val app = context.applicationContext
    private val pm = app.packageManager
    override val ownPackage: String = app.packageName
    private val labels = ConcurrentHashMap<String, Optional<String>>()
    @Volatile private var home: Pair<Long, Set<String>>? = null
    @Volatile private var admins: Pair<Long, Set<String>>? = null

    override fun label(packageName: String): String? = labels.getOrPut(packageName) { Optional.ofNullable(readLabel(packageName)) }.orElse(null)

    private fun readLabel(packageName: String): String? = try {
        val info = if (Build.VERSION.SDK_INT >= 33) pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        else @Suppress("DEPRECATION") pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(info).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    override fun homePackages(): Set<String> = fresh(home) { readHome().also { home = SystemClock.elapsedRealtime() to it } }

    override fun deviceAdmins(): Set<String> = fresh(admins) { readAdmins().also { admins = SystemClock.elapsedRealtime() to it } }

    private inline fun fresh(cached: Pair<Long, Set<String>>?, read: () -> Set<String>): Set<String> =
        cached?.takeIf { SystemClock.elapsedRealtime() - it.first < CACHE_MILLIS }?.second ?: read()

    private fun readHome(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val r = if (Build.VERSION.SDK_INT >= 33) pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        else @Suppress("DEPRECATION") pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        // "android" is the chooser when no default is set: not a launcher.
        return setOfNotNull(r?.activityInfo?.packageName?.takeIf { it != "android" })
    }

    private fun readAdmins(): Set<String> =
        app.getSystemService(DevicePolicyManager::class.java)?.activeAdmins.orEmpty().map { it.packageName }.toSet()

    private companion object {
        const val CACHE_MILLIS = 5_000L
    }
}

/** Reads the label off the main thread (PackageManager may block). */
internal suspend fun AndroidAppPolicy.effectiveOffMain(packageName: String): AppLevel = withContext(Dispatchers.IO) { effective(packageName) }
