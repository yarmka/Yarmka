package com.yarmka.app

import android.content.Context
import android.view.View
import android.webkit.WebView

/** WebView that always reports itself as visible, so Chromium never throttles/suspends the page in the background. */
class KeepWebView(ctx: Context) : WebView(ctx) {
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(View.VISIBLE)
    }
}

/** Keeps the two WebViews (and the session state) alive across Activity re-creation, so the pages are never reloaded. */
object Holder {
    var notebook: KeepWebView? = null
    var linux: KeepWebView? = null
    var state: HashMap<String, Any?>? = null

    fun clear() {
        notebook = null
        linux = null
        state = null
    }
}
