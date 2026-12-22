package com.yc.loudnorm

import android.os.Bundle
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {
    private val settingsPanel by lazy { SettingsPanel(this) }

    private val chooseFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        settingsPanel.onFolderPicked(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        settingsPanel.bind(findViewById(android.R.id.content)) {
            chooseFolder.launch(null)
        }
    }

    override fun onResume() {
        super.onResume()
        settingsPanel.refresh()
    }
}
