package io.github.aman99dex.relaymesh

import android.Manifest
import android.os.Build
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.rule.GrantPermissionRule
import io.github.aman99dex.relaymesh.core.Contact as CoreContact
import io.github.aman99dex.relaymesh.core.ContactCard
import io.github.aman99dex.relaymesh.core.Identity
import io.github.aman99dex.relaymesh.core.LanTransport
import io.github.aman99dex.relaymesh.core.MemoryStore
import io.github.aman99dex.relaymesh.core.MeshNode
import io.github.aman99dex.relaymesh.core.Messenger
import io.github.aman99dex.relaymesh.core.Status
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The real app on a real Android runtime: Compose UI, SQLCipher, Android's libsignal build, the
 * foreground service and TCP sockets. The other person ("Laptop") is a second node that can reach
 * the phone only through a third, as in the desktop demo.
 */
class ChatOnDeviceTest {
    private val permissions = BleTransport.permissions().toList() +
        if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()

    @get:Rule(order = 0) val granted: GrantPermissionRule = GrantPermissionRule.grant(*permissions.toTypedArray())
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private class Node(name: String, dial: Int, listen: Int? = null) : Messenger.Listener {
        val received = LinkedBlockingQueue<String>()
        val delivered = LinkedBlockingQueue<String>()
        val mesh = MeshNode(Identity.generate(), MemoryStore(), this).apply {
            add(LanTransport(listen, listOf(InetSocketAddress("127.0.0.1", dial)), mtu = 185))
        }
        val card = mesh.call { card(name) }.get()
        override fun onMessage(from: CoreContact, id: String, text: String, sentAt: Long) { received += "${from.name}: $text" }
        override fun onStatus(id: String, status: Status) { if (status == Status.DELIVERED) delivered += id }
    }

    private val relay = Node("Relay", dial = MeshService.LAN_PORT, listen = 47999)
    private val laptop = Node("Laptop", dial = 47999)

    @After fun stop() { relay.mesh.stop(); laptop.mesh.stop() }

    private fun waitFor(text: String) = ui.waitUntil(30_000) { ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun type(field: String, text: String) = ui.onNode(hasText(field) and hasSetTextAction()).performTextInput(text)

    @Test fun phoneAndLaptopChatThroughARelay() {
        val app = ui.activity.application as RelayMeshApp
        if (app.displayName.isEmpty()) {
            type("Display name", "Phone")
            ui.onNodeWithText("Continue").performClick()
        }
        waitFor("Connected")

        ui.onNodeWithText("Paste").performClick()
        type("Contact code", laptop.card)
        ui.onNodeWithText("Add contact").performClick()
        waitFor("Added Laptop")
        val phone = ContactCard.decode(runBlocking { app.myCard() })!!
        val phoneKey = laptop.mesh.call { addContact(phone).key }.get()

        val laptopKey = laptop.mesh.call { address }.get()
        ui.onNodeWithText("Laptop").performClick()
        type("Message", "hello from the phone")
        ui.onNodeWithText("Send").performClick()
        assertEquals("${app.displayName}: hello from the phone", laptop.received.poll(30, TimeUnit.SECONDS))
        waitFor("Delivered")

        laptop.mesh.call { send(phoneKey, "hello from the laptop") }.get()
        waitFor("hello from the laptop")
        assertNotNull(laptop.delivered.poll(30, TimeUnit.SECONDS))

        assertEquals(laptopKey, app.visibleContact)
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED) // as when the user goes to another app
        assertNull("a chat in the background must not silence notifications", app.visibleContact)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitUntil(5_000) { app.visibleContact == laptopKey }

        ui.activityRule.scenario.recreate()
        waitFor("hello from the laptop") // back in the same conversation, read from the database
        waitFor("hello from the phone")
    }
}
