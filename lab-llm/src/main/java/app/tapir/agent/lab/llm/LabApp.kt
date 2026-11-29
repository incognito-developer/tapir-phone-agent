package app.tapir.agent.lab.llm

import android.app.Application

class LabApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Counts process starts (survival test). Then opens the model store in the background
        // (local files only; no network) with the model hold on. Nothing is loaded here: a new
        // process, including one Android restarted, always starts idle.
        ProcessInfo.recordStart(this)
        LabController.init(this)
    }
}
