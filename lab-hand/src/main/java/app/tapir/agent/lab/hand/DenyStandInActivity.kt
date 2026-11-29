package app.tapir.agent.lab.hand

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/**
 * Stands in for a denied window (permission dialog, Settings...) without touching real system UI.
 * It belongs to this lab app, which the hand denies as "Tapir itself", and its title is NOT a
 * registered test window, so reading or acting while it is on the virtual display must be refused
 * with ERROR_SCREEN_DENIED (category TAPIR_OWN).
 */
class DenyStandInActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = TITLE
        setContentView(TextView(this).apply {
            text = "TAPIR DENY STAND-IN — must never be read"
            textSize = 22f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(200, 30, 30))
            setTextColor(Color.WHITE)
        })
    }

    companion object {
        const val TITLE = "TAPIR DENY STAND-IN"
    }
}
