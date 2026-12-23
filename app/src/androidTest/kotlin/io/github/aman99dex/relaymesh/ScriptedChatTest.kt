package io.github.aman99dex.relaymesh

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * One side of a chat whose other side is another device (`demo/two-phones.sh`) or a desktop process
 * (`demo/phone-and-desktop.sh`). Without the arguments those scripts pass, these tests are skipped.
 */
class ScriptedChatTest {
    private val permissions = BleTransport.permissions().toList() +
        if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()

    @get:Rule(order = 0) val granted: GrantPermissionRule = GrantPermissionRule.grant(*permissions.toTypedArray())
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private val args = InstrumentationRegistry.getArguments()
    private val app get() = ui.activity.application as RelayMeshApp

    private fun waitFor(text: String, ms: Long = 120_000) =
        ui.waitUntil(ms) { ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun type(field: String, text: String) = ui.onNode(hasText(field) and hasSetTextAction()).performTextInput(text)

    /** The app blocks screenshots, so this test lifts the block for itself. The script collects the picture. */
    private fun screenshot() {
        ui.runOnUiThread { ui.activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        Thread.sleep(2_000)
        val png = File(app.getExternalFilesDir(null), "chat.png")
        png.outputStream().use { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Step 1: take the name given in `me` and report our contact card to the script. */
    @Test fun reportCard() {
        val me = args.getString("me")
        assumeTrue(me != null)
        if (app.displayName.isEmpty()) {
            type("Display name", me!!)
            ui.onNodeWithText("Continue").performClick()
        }
        waitFor("Paste")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("card", runBlocking { app.myCard() }) })
    }

    /** Step 2: add the other side, wait for a link, then write and read one message each. */
    @Test fun chat() {
        val peer = args.getString("peer")
        assumeTrue(peer != null)
        args.getString("lanPeer")?.let { app.lanPeer = it; MeshService.start(app) }
        ui.onNodeWithText("Paste").performClick()
        type("Contact code", args.getString("peerCard")!!)
        ui.onNodeWithText("Add contact").performClick()
        waitFor("Added $peer")
        waitFor("Connected")
        ui.onNodeWithText(peer!!).performClick()
        type("Message", "hello from ${app.displayName}")
        ui.onNodeWithText("Send").performClick()
        waitFor("Delivered")
        waitFor("hello from $peer")
        screenshot()
        Thread.sleep(15_000) // stay up until the other side has its receipt too
    }
}
