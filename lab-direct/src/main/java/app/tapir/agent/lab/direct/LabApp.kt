package app.tapir.agent.lab.direct

import android.app.Application
import app.tapir.agent.direct.DirectConfig
import app.tapir.agent.direct.DirectControl
import app.tapir.agent.direct.core.TestTarget

class LabApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Runs before the accessibility service is created (same process).
        DirectControl.configure(
            this,
            DirectConfig(
                overlay = LabOverlay,
                testTargets = setOf(TestTarget(packageName, DummyActivity.TITLE)),
            ),
        )
    }
}
