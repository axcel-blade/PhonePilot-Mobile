package app.phonepilot

import app.phonepilot.net.PairingCode
import app.phonepilot.net.Session
import app.phonepilot.net.Transport
import app.phonepilot.net.phoneId
import app.phonepilot.protocol.Message
import app.phonepilot.protocol.PhoneException
import app.phonepilot.protocol.Protocol
import app.phonepilot.protocol.string
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class ProtocolTest {
    private val folder = File(System.getProperty("protocolDir")!!)
    private fun text(name: String) = File(folder, name).readText().replace("\r\n", "\n")
    private fun fixtures(name: String) =
        Json.parseToJsonElement(text("fixtures/$name.json")).jsonArray.map { it.jsonObject }
    private val JsonObject.valid get() = getValue("valid").jsonPrimitive.boolean

    @Test
    fun copiesWereNotEditedHere() {
        for (line in text("SHA256SUMS").lines().filter(String::isNotEmpty)) {
            val (sum, name) = line.split("  ")
            val actual = MessageDigest.getInstance("SHA-256").digest(text(name).toByteArray())
            assertEquals(name, sum, actual.joinToString("") { "%02x".format(it) })
        }
    }

    @Test
    fun messagesMatchTheSharedFixtures() {
        for (case in fixtures("messages")) {
            val message = case.getValue("message")
            assertEquals(case.string("name"), case.valid, Protocol.isValidMessage(message))
            if (case.valid) {
                val copy = Protocol.encode(Protocol.parse(message.toString()))
                assertEquals(message, Json.parseToJsonElement(copy))
            }
        }
    }

    @Test
    fun parametersMatchTheSharedFixtures() {
        for (case in fixtures("tool-params")) {
            val value = case.getValue("params")
            assertEquals(case.toString(), case.valid, Protocol.isValid("params", case.string("tool")!!, value))
        }
        for (case in fixtures("phone")) {
            val value = case.getValue("value")
            val actual = Protocol.isValid(case.string("kind")!!, case.string("name")!!, value)
            assertEquals(case.toString(), case.valid, actual)
        }
    }

    @Test
    fun pairingCodeAcceptsOnlyCompleteCodes() {
        val key = "A".repeat(43)
        val good = """{"phonepilot":1,"name":"PC","secret":"$key","pin":"$key","usbPort":1,"wifiPort":2,""" +
            """"hosts":["192.168.1.2","evil.test","1.2.3.999"]}"""
        val code = PairingCode.parse(good)
        assertNotNull(code)
        assertEquals(listOf("192.168.1.2"), code!!.pc.hosts)
        fun address(text: String) =
            PairingCode.parse(good.dropLast(1) + ""","bluetooth":"$text"}""")!!.pc.bluetooth
        assertNull(code.pc.bluetooth)
        assertEquals("AA:BB:CC:DD:EE:0F", address("AA:BB:CC:DD:EE:0F"))
        assertNull(address("not an address"))
        for (bad in listOf("", "hello", "[]", good.replace(key, "short"), good.replace(":1,\"name", ":2,\"name"))) {
            assertNull(bad, PairingCode.parse(bad))
        }
    }

    @Test
    fun phoneIdIsTheSameAsOnThePc() {
        assertEquals("phone-0000000000000000", phoneId("A".repeat(43)))
    }
}

class SessionTest {
    private class FakeTransport : Transport {
        val sent = java.util.concurrent.LinkedBlockingQueue<Message>()
        var message: (String) -> Unit = {}
        var closed: () -> Unit = {}
        var isClosed = false
        override suspend fun connect() = Unit
        override fun send(message: String) {
            sent += Protocol.parse(message)
        }
        override fun onMessage(handler: (String) -> Unit) {
            message = handler
        }
        override fun onClose(handler: () -> Unit) {
            closed = handler
        }
        override fun close() {
            isClosed = true
            closed()
        }
        fun next(): Message? = sent.poll(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    private val transport = FakeTransport()
    private fun session(handle: suspend (String, JsonObject) -> JsonObject) =
        Session(CoroutineScope(Dispatchers.Default), transport, handle)
    private fun ask(id: String, method: String = "tap", params: String = """{"x":1,"y":1}""", timeout: Int = 1000) =
        transport.message("""{"v":1,"type":"request","id":"$id","method":"$method","params":$params,"timeoutMs":$timeout}""")

    private fun failureCode() = (transport.next() as Message.Failure).error.code

    @Test
    fun answersRequestsAndTypedErrors() {
        session { _, params -> if ("x" in params) params else throw PhoneException("stale_element", "Gone.") }
        ask("1")
        assertEquals("1", (transport.next() as Message.Success).id)
        ask("2", params = """{"elementId":"a:1"}""")
        assertEquals("stale_element", failureCode())
    }

    @Test
    fun refusesUnknownMethodsBadParametersAndHidesCrashes() {
        session { _, _ -> error("private text") }
        ask("1", method = "shell")
        assertEquals("unsupported", failureCode())
        ask("2", params = """{"x":-1,"y":1}""")
        assertEquals("invalid_request", failureCode())
        ask("3")
        val crash = transport.next() as Message.Failure
        assertEquals("internal", crash.error.code)
        assertTrue("private" !in crash.error.message.orEmpty())
    }

    @Test
    fun stopsWorkWhenCancelledTimedOutOrDisconnected() {
        val ended = java.util.concurrent.LinkedBlockingQueue<String>()
        val started = java.util.concurrent.LinkedBlockingQueue<String>()
        session { _, _ ->
            started += "x"
            try {
                awaitCancellation()
            } finally {
                ended += "x"
            }
        }
        fun wait(queue: java.util.concurrent.LinkedBlockingQueue<String>) =
            assertNotNull(queue.poll(2, java.util.concurrent.TimeUnit.SECONDS))
        ask("1", timeout = 60_000)
        wait(started)
        transport.message("""{"v":1,"type":"cancel","id":"1"}""")
        wait(ended)
        ask("2", timeout = 20)
        wait(ended)
        assertEquals("timeout", failureCode())
        started.clear()
        ask("3", timeout = 60_000)
        wait(started)
        transport.close()
        wait(ended)
    }

    @Test
    fun runsARepeatedRequestOnlyOnceAndDropsNonsense() {
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        session { _, params ->
            runs++
            gate.await()
            params
        }
        ask("1")
        ask("1")
        gate.complete(Unit)
        assertTrue(transport.next() is Message.Success)
        assertEquals(1, runs)
        transport.message("""{"v":9}""")
        assertTrue(transport.isClosed)
    }
}
