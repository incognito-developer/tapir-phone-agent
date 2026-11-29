package app.tapir.agent.pilot

/**
 * Wording checks on an action's intent and stated reason, done in code so they do not depend on
 * the model. A pattern made of ASCII is a case-insensitive regular expression matched as whole
 * words; any other pattern (Korean) matches as a substring, since Korean attaches particles to
 * words. Extend a list by adding patterns.
 */
class RiskWords(patterns: List<String>) {
    private val matchers: List<Pair<String, (String) -> Boolean>> = patterns.map { p ->
        if (p.all { it.code < 128 }) {
            val re = Regex("\\b(?:$p)\\b", RegexOption.IGNORE_CASE)
            p to { s: String -> re.containsMatchIn(s) }
        } else {
            p to { s: String -> s.contains(p, ignoreCase = true) }
        }
    }

    /** The first pattern that matches any of [texts], or null. */
    fun match(vararg texts: String): String? {
        val text = texts.joinToString("\n") { it.replace(IN_ORDER_TO, " ") }
        return matchers.firstOrNull { (_, m) -> m(text) }?.first
    }

    companion object {
        /** "in order to" is not about ordering anything. */
        private val IN_ORDER_TO = Regex("\\bin order to\\b", RegexOption.IGNORE_CASE)

        /** Payment, order, send, delete, install, grant-permission, call and account-change wording. */
        val CONFIRM_ENGLISH = listOf(
            "pay(s|ing|ment|ments)?", "purchas(e|es|ing)", "buy(s|ing)?", "check ?out", "order(s|ing)?",
            "subscri(be|bes|bing|ption)", "transfer(s|ring)?", "send(s|ing)?", "post(s|ing)?", "publish(es|ing)?",
            "submit(s|ting)?", "delet(e|es|ing)", "remov(e|es|ing)", "eras(e|es|ing)", "uninstall(s|ing)?",
            "install(s|ing)?", "permissions?", "grant(s|ing)?", "allow(s|ing)?", "call(s|ing)?", "dial(s|ing)?",
            "accounts?", "sign(ing)? ?out", "log(ging)? ?out", "unsubscribe",
        )
        /**
         * Money-moving wording: a confirmation with it in the intent or the stated reason is asked
         * every time, whatever the user approved for the task ([TaskApproval]). Also in the
         * CONFIRM lists, which decide whether it is asked at all.
         */
        val MONEY_ENGLISH = listOf("pay(s|ing|ment|ments)?", "transfer(s|ring)?")
        val MONEY_KOREAN = listOf("결제", "송금", "이체", "충전")

        val CONFIRM_KOREAN = listOf(
            "결제", "구매", "구입", "주문", "송금", "이체", "보내", "전송", "발송", "게시", "등록", "제출", "삭제", "지우",
            "제거", "설치", "권한", "허용", "전화", "통화", "계정", "탈퇴", "로그아웃", "구독", "충전",
        )

        /**
         * The values themselves: passwords, PINs, one-time and verification codes, card numbers.
         * Typing them, editing them or pressing the keys of a PIN or password keypad is the user's.
         */
        val VALUE_ENGLISH = listOf(
            "passwords?", "passcodes?", "pin", "otp", "one-time", "verification codes?", "security codes?", "cvc", "cvv",
            "card numbers?",
        )
        val VALUE_KOREAN = listOf(
            "비밀번호", "암호", "인증번호", "인증 번호", "인증코드", "보안코드", "카드번호", "카드 번호", "핀번호", "공인인증",
        )

        /**
         * Signing in. Getting to a sign-in screen is the agent's (a Sign in link, Enter in the
         * address bar); typing into its form is not, whatever the field is.
         */
        val LOGIN_ENGLISH = listOf("log(ging)?[- ]?in", "sign(ing)?[- ]?in", "credentials?")
        val LOGIN_KOREAN = listOf("로그인")

        val CONFIRM = RiskWords(CONFIRM_ENGLISH + CONFIRM_KOREAN)
        val MONEY = RiskWords(MONEY_ENGLISH + MONEY_KOREAN)
        val VALUE = RiskWords(VALUE_ENGLISH + VALUE_KOREAN)
        val LOGIN = RiskWords(LOGIN_ENGLISH + LOGIN_KOREAN)
    }
}

/**
 * Which screen actions are refused in code as a sign-in, password, code or card step, by the
 * wording the model gave them (the field itself is checked on the device as well):
 * - type_text and the text edits: [RiskWords.VALUE] or [RiskWords.LOGIN] in the intent, or
 *   [RiskWords.VALUE] in the expected text (the e-mail on a sign-in form is the user's too);
 * - tap and press_enter: [RiskWords.VALUE] in the intent only (the keys of a PIN or password
 *   keypad). Sign-in wording and the expected text do not stop them: going to the sign-in
 *   screen, a "Sign in" button and Enter in the address bar are fine.
 * Every other action is never refused here.
 */
internal object SecretSteps {
    fun refuses(a: Action.Screen): Boolean = when (a) {
        is Action.TypeText, is Action.EditText ->
            RiskWords.VALUE.match(a.meta.intent) != null || RiskWords.LOGIN.match(a.meta.intent) != null ||
                RiskWords.VALUE.match(a.meta.expected) != null
        is Action.Tap, is Action.PressEnter -> RiskWords.VALUE.match(a.meta.intent) != null
        else -> false
    }
}
