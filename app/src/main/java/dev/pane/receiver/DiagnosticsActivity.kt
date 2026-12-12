package dev.pane.receiver

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.TextView

/** The technical log, tucked away from the main screen. Handy for bug reports. */
class DiagnosticsActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var logText: TextView
    private lateinit var scroll: ScrollView

    private val listener: (String) -> Unit = { line ->
        ui.post {
            logText.append(line)
            if (logText.length() > 100_000) logText.text = LogBus.shareText()
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        logText = findViewById(R.id.logText)
        scroll = findViewById(R.id.logScroll)

        findViewById<android.view.View>(R.id.back).setOnClickListener { finish() }
        findViewById<android.view.View>(R.id.share).setOnClickListener {
            share(getString(R.string.diagnostics_share_subject), LogBus.shareText())
        }
        findViewById<android.view.View>(R.id.sharePrev).setOnClickListener {
            share(getString(R.string.diagnostics_share_prev_subject), LogBus.previousRunText())
        }
        findViewById<android.view.View>(R.id.clear).setOnClickListener {
            LogBus.clear()
            logText.text = ""
        }
        logText.text = LogBus.shareText()
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onStart() {
        super.onStart()
        LogBus.addListener(listener)
    }

    override fun onStop() {
        LogBus.removeListener(listener)
        super.onStop()
    }

    private fun share(subject: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, subject))
    }
}
