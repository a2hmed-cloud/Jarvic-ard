package com.jarvis.assistant.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.ModelProfile
import com.jarvis.assistant.ProviderConfig
import com.jarvis.assistant.Settings
import com.jarvis.assistant.accessibility.ScreenSnapshot
import com.jarvis.assistant.ai.ModelGate
import com.jarvis.assistant.ai.TaskKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneAgentSteeringTest {

    private lateinit var ctx: Context
    private lateinit var settings: Settings

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        settings = Settings(ctx).apply {
            speechLanguage = "ar"
            confirmSensitive = false
            maxSteps = 6
        }
    }

    private fun testGate() = object : ModelGate {
        override fun plan(task: String, kind: TaskKind): List<ModelProfile> = listOf(
            ModelProfile(
                name = "TestCloud",
                providerId = "custom",
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
            )
        )
    }

    private class FakeScreen(var text: String = "[1] Button \"Wrong\"\n[2] Button \"Correct\"") : PhoneScreen {
        val actions = mutableListOf<String>()
        override fun appLabel(packageName: String): String? = null
        override fun readScreen(maxElements: Int) = ScreenSnapshot(text, emptyMap(), "com.example.app")
        override fun labelOf(id: Int) = "Item $id"
        override fun labelAt(x: Float, y: Float) = "Point"
        override fun tap(id: Int, canAct: () -> Boolean, confirmed: Boolean): String {
            actions += "tap:$id"
            return "Tapped item $id."
        }
        override fun longPress(id: Int) = "Long-pressed"
        override fun tapPoint(x: Float, y: Float) = "Tapped point"
        override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) = true
        override fun typeText(elementId: Int?, text: String, pressEnter: Boolean, confirmed: Boolean) = "Typed"
        override fun scroll(elementId: Int?, direction: String) = "Scrolled"
        override fun pressKey(key: String) = "Pressed $key"
        override fun openApp(name: String) = "Opened $name"
        override fun screenshot() = ByteArray(0) to 1f
    }

    private class SteeringHost : AgentHost {
        val events = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        private val hints = ArrayDeque<String>()
        @Volatile var paused = false
        private val pauseLock = Object()
        override var isCancelled = false

        fun pause() {
            synchronized(pauseLock) {
                paused = true
            }
        }

        fun resume(hint: String? = null) {
            synchronized(pauseLock) {
                if (hint != null) hints.addLast(hint)
                paused = false
                pauseLock.notifyAll()
            }
        }

        fun addHint(hint: String) {
            synchronized(pauseLock) {
                hints.addLast(hint)
            }
        }

        override fun status(text: String) {}
        override fun ask(question: String): String? = null
        override fun speak(text: String) {
            spoken += text
            events += "speak:$text"
        }
        override fun waitIfPaused() {
            synchronized(pauseLock) {
                while (paused && !isCancelled) pauseLock.wait(50)
            }
        }
        override fun drainHints(): List<String> = synchronized(pauseLock) {
            if (hints.isEmpty()) emptyList() else hints.toList().also { hints.clear() }
        }
        override fun hasPendingHint(): Boolean = synchronized(pauseLock) { hints.isNotEmpty() }
    }

    @Test
    fun midTaskHintWhileModelThinkingSkipsStaleActionAndContinuesSameSession() {
        val screen = FakeScreen()
        val host = SteeringHost()
        val receivedUserMessages = mutableListOf<String?>()
        val receivedToolOutputs = mutableListOf<List<ToolOutput>>()
        val inStep1Send = CountDownLatch(1)
        val allowStep1Return = CountDownLatch(1)
        var step = 0

        val session = object : ChatSession {
            override fun send(userText: String?, toolOutputs: List<ToolOutput>): AssistantTurn {
                receivedUserMessages += userText
                receivedToolOutputs += toolOutputs
                return when (step++) {
                    0 -> {
                        inStep1Send.countDown()
                        allowStep1Return.await(5, TimeUnit.SECONDS)
                        // Model originally picked the wrong button before user woke Jarvis with a hint.
                        AssistantTurn("", listOf(ToolCall("c1", "tap", JSONObject().put("element_id", 1))))
                    }
                    1 -> {
                        // After hint, model understands, calls tell_user first, then next step executes.
                        AssistantTurn("", listOf(ToolCall("c2", "tell_user", JSONObject().put("text", "فهمتك، هضغط على الزرار الصح دلوقتي."))))
                    }
                    2 -> {
                        AssistantTurn("", listOf(ToolCall("c3", "tap", JSONObject().put("element_id", 2))))
                    }
                    else -> {
                        AssistantTurn("", listOf(ToolCall("c4", "finish", JSONObject().put("summary", "تمام، دوست على الزرار الصح.").put("success", true))))
                    }
                }
            }
        }

        var sessionCreateCount = 0
        val agent = PhoneAgent(
            settings = settings,
            host = host,
            gate = testGate(),
            screenProvider = { FakeScreenWithEvents(screen, host.events) },
            sessionFactory = { _, _, _ -> sessionCreateCount++; session },
            settleScale = 0.0,
        )

        var result: AgentResult? = null
        val done = CountDownLatch(1)
        Thread {
            result = agent.run("افتح الإعدادات الصحيحة")
            done.countDown()
        }.start()

        assertTrue(inStep1Send.await(2, TimeUnit.SECONDS))
        // Simulate waking Jarvis mid-request, pausing, giving a hint, then resuming.
        host.pause()
        allowStep1Return.countDown()
        Thread.sleep(60)
        assertTrue("wrong tap must not run while paused", screen.actions.isEmpty())
        host.resume("لا مش الأول، اضغط على الزرار التاني وقولي الأول")

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(result!!.success)
        assertEquals(1, sessionCreateCount) // Kept exact same session without restarting.
        assertEquals(listOf("tap:2"), screen.actions) // Stale tap:1 was skipped cleanly!
        assertTrue(receivedToolOutputs[1].first().isError) // Model was told c1 was cancelled due to user guidance.
        assertTrue(receivedUserMessages[1]!!.contains("اضغط على الزرار التاني"))
        // Spoke before executing tap:2.
        assertEquals(listOf("speak:فهمتك، هضغط على الزرار الصح دلوقتي.", "tap:2"), host.events)
    }

    @Test
    fun spokenReplyAlongsideToolCallAfterHintSpeaksBeforeExecuting() {
        val screen = FakeScreen()
        val host = SteeringHost()
        var turnIndex = 0

        val session = object : ChatSession {
            override fun send(userText: String?, toolOutputs: List<ToolOutput>): AssistantTurn {
                return when (turnIndex++) {
                    0 -> {
                        // Simulate user waking and queuing a hint right after action 1 is chosen.
                        host.addHint("اتأكد الأول وبعدين دوس")
                        AssistantTurn("", listOf(ToolCall("c1", "tap", JSONObject().put("element_id", 1))))
                    }
                    1 -> {
                        // Model returns prose reply + tool call together after consuming the hint.
                        AssistantTurn("حاضر، هدوس على الزرار التاني دلوقتي.", listOf(ToolCall("c2", "tap", JSONObject().put("element_id", 2))))
                    }
                    else -> {
                        AssistantTurn("", listOf(ToolCall("c3", "finish", JSONObject().put("summary", "تم التنفيذ.").put("success", true))))
                    }
                }
            }
        }

        val agent = PhoneAgent(
            settings = settings,
            host = host,
            gate = testGate(),
            screenProvider = { FakeScreenWithEvents(screen, host.events) },
            sessionFactory = { _, _, _ -> session },
            settleScale = 0.0,
        )

        val result = agent.run("اعمل المهمة")
        assertTrue(result.success)
        assertEquals(listOf("speak:حاضر، هدوس على الزرار التاني دلوقتي.", "tap:2"), host.events)
    }

    @Test
    fun toolSpecsIncludeTellUserForBothLocalAndCloudModels() {
        assertTrue(PhoneAgent.toolSpecs(onPhone = false, screenshots = false).any { it.name == "tell_user" })
        assertTrue(PhoneAgent.toolSpecs(onPhone = true, screenshots = false).any { it.name == "tell_user" })
        assertTrue(PhoneAgent.staticPrompt(onPhone = false).contains("tell_user"))
        assertTrue(PhoneAgent.staticPrompt(onPhone = true).contains("tell_user"))
    }

    @Test
    fun blankPauseResumesWithoutCancellingOrRestarting() {
        val screen = FakeScreen()
        val host = SteeringHost()
        var step = 0
        val session = object : ChatSession {
            override fun send(userText: String?, toolOutputs: List<ToolOutput>): AssistantTurn {
                return if (step++ == 0) {
                    host.pause()
                    Thread {
                        Thread.sleep(60)
                        host.resume(null) // User said nothing -> resumes seamlessly.
                    }.start()
                    AssistantTurn("", listOf(ToolCall("c1", "tap", JSONObject().put("element_id", 1))))
                } else {
                    AssistantTurn("", listOf(ToolCall("c2", "finish", JSONObject().put("summary", "خلصت.").put("success", true))))
                }
            }
        }
        val agent = PhoneAgent(
            settings = settings,
            host = host,
            gate = testGate(),
            screenProvider = { screen },
            sessionFactory = { _, _, _ -> session },
            settleScale = 0.0,
        )
        val result = agent.run("افتح الصفحة")
        assertTrue(result.success)
        assertEquals(listOf("tap:1"), screen.actions)
        assertFalse(host.spoken.isNotEmpty())
    }

    private class FakeScreenWithEvents(
        private val delegate: FakeScreen,
        private val events: MutableList<String>,
    ) : PhoneScreen by delegate {
        override fun tap(id: Int, canAct: () -> Boolean, confirmed: Boolean): String {
            events += "tap:$id"
            return delegate.tap(id, canAct, confirmed)
        }
    }
}
