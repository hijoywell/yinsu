package com.yinsu.app.testing

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Makes the instrumentation package visible and explains how it is used. Not in the Yinsu APK. */
class TestPackageActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "Yinsu Android Tests — run with the Android instrumentation runner."
        })
    }
}
