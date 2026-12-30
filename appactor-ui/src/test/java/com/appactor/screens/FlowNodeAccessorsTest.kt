package com.appactor.screens

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowNodeAccessorsTest {
    @Test
    fun `partIndex reads integers and rejects fractional or non-numeric values`() {
        val intNode = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container","partIndex":3}""").jsonObject,
        )
        val doubleIntNode = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container","partIndex":4.0}""").jsonObject,
        )
        val fracNode = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container","partIndex":1.5}""").jsonObject,
        )
        val strNode = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container","partIndex":"2"}""").jsonObject,
        )

        assertEquals(3, intNode.partIndex)
        assertEquals(4, doubleIntNode.partIndex)
        assertNull(fracNode.partIndex)
        assertNull(strNode.partIndex)
    }

    @Test
    fun `stableIdentity follows nodeId then id then path scoped by screenId`() {
        val withNodeId = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container","nodeId":"n_1","id":"legacy_1"}""").jsonObject,
        )
        val withId = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container","id":"btn_cta"}""").jsonObject,
        )
        val bare = ScreenNodeSerializer.decodeObject(
            Json.parseToJsonElement("""{"type":"Container"}""").jsonObject,
        )

        assertEquals("paywall:n_1", withNodeId.stableIdentity("paywall", "body.0"))
        assertEquals("paywall:btn_cta", withId.stableIdentity("paywall", "body.1"))
        assertEquals("paywall:body.2", bare.stableIdentity("paywall", "body.2"))
    }

    @Test
    fun `header leading and trailing decode nested ScreenNode buttons cleanly`() {
        val headerObj = Json.parseToJsonElement(
            """
            {
              "type": "ScreenHeader",
              "title": "Plan",
              "leading": null,
              "trailing": {
                "type": "Button",
                "id": "close_btn",
                "onTap": { "type": "close" },
                "child": { "type": "Text", "text": [{ "type": "literal", "value": "Close" }] }
              }
            }
            """.trimIndent(),
        ) as JsonObject
        val header = ScreenNodeSerializer.decodeObject(headerObj)

        assertNull(header.headerLeading())
        val trailing = header.headerTrailing()
        assertNotNull(trailing)
        assertEquals("Button", trailing?.type)
        assertEquals("close_btn", trailing?.id)
        assertEquals("Text", trailing?.child?.type)
        assertEquals("close", trailing?.properties?.get("onTap").jsonObj()?.get("type").jsonString())
    }

    @Test
    fun `adaptiveColorHex selects light or dark without re-multiplying opacity`() {
        val adaptive = Json.parseToJsonElement(
            """{"token":"secondaryLabel","opacity":0.6,"light":"#3C3C4399","dark":"#EBEBF599"}""",
        )
        assertEquals("#3C3C4399", adaptive.adaptiveColorHex(isDark = false))
        assertEquals("#EBEBF599", adaptive.adaptiveColorHex(isDark = true))
        assertEquals("#FF0000FF", Json.parseToJsonElement("\"#FF0000FF\"").adaptiveColorHex(isDark = true))
        assertNull(Json.parseToJsonElement("null").adaptiveColorHex(isDark = false))
        assertTrue(Json.parseToJsonElement("true").jsonBool() == true)
        assertNull(Json.parseToJsonElement("\"true\"").jsonBool())
    }
}
