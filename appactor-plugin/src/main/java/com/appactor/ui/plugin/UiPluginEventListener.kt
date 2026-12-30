package com.appactor.ui.plugin

/** Receives UI bridge lifecycle, action, permission, and URL events as JSON strings. */
public fun interface UiPluginEventListener {
    /** Called with an event name and its serialized JSON payload. */
    public fun onEvent(eventName: String, json: String)
}
