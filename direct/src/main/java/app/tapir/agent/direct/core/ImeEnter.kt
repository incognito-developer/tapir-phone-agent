package app.tapir.agent.direct.core

/**
 * Enter on the focused input field through AccessibilityAction.ACTION_IME_ENTER (API 30+): the
 * field runs its editor action (search, go, send, done). Pure, so the outcome rules are tested.
 */
object ImeEnter {
    /**
     * @param focused an input field of an app has input focus.
     * @param supported it offers ACTION_IME_ENTER.
     * @param perform runs the action; false: the field did not take it.
     */
    fun outcome(focused: Boolean, supported: Boolean, perform: () -> Boolean): DirectResult<Unit> = when {
        !focused -> DirectResult.Refused(Refusal.NoFocusedField)
        !supported -> DirectResult.Refused(Refusal.ActionUnsupported)
        !perform() -> DirectResult.Failed(Failure.NODE_ACTION_FAILED, "the field did not take Enter")
        else -> DirectResult.Ok(Unit)
    }
}
