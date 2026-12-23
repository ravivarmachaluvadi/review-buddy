package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.util.concurrent.CancellationException
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.event.DocumentEvent

/** The settings page. Get Models and Test use what is typed, before Apply, and send no code. */
class AiSettingsForm : Disposable {

    internal val provider = ComboBox(Provider.entries.toTypedArray()).apply { renderer = LabelRenderer() }
    internal val url = JBTextField()
    internal val key = JBPasswordField()
    internal val model = ComboBox<String>().apply { isEditable = true }
    internal val getModels = JButton(GET_MODELS)
    internal val test = JButton(TEST)
    internal val warning = text("This address is not encrypted (http): anyone between here and there can read the code and your API key. Use https if the server has it.")
    internal val result = text("")
    internal val aboutUrl = text("").apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }
    internal val aboutKey = text("").apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }

    /** Reading or saving the key, or waiting for the server. */
    internal val busy: Boolean get() = loading > 0 || check != null

    private val settings = AiSettings.getInstance()
    private var loading = 0
    private var check: Check? = null
    private var disposed = false

    private class Fields(val url: String, val model: String)

    /** The provider whose address and model the fields hold; with None chosen, the last one before. */
    private var shown = Provider.OPENAI_COMPATIBLE

    /** What the fields held for the providers not [shown], until Apply. */
    private val aside = HashMap<Provider, Fields>()

    /** Saved keys read so far, by the server they belong to. */
    private val savedKeys = HashMap<String, String?>()

    /** The key field holds what the user typed, not a saved key; only then does Apply save it. */
    private var keyTyped = false
    private var filling = false

    /** The ready-made ones are internal in 2025.2 (textListCellRenderer) or on their way out in 2026.2 (SimpleListCellRenderer.create). */
    private class LabelRenderer : ColoredListCellRenderer<Provider>() {
        override fun customizeCellRenderer(list: JList<out Provider>, value: Provider?, index: Int, selected: Boolean, hasFocus: Boolean) {
            append(value?.label.orEmpty())
        }
    }

    private class Check(val button: JButton) {
        @Volatile var cancelled = false
    }

    val component: JComponent = panel {
        row("Provider:") { cell(provider).comment("With None, nothing can be sent. Review Buddy AI then only shows and copies the text.") }
        rowsRange {
            row("Base URL:") { cell(url).align(AlignX.FILL) }
            row("") { cell(aboutUrl).align(AlignX.FILL) }
            row("") { cell(warning).align(AlignX.FILL) }
            row("API key:") { cell(key).columns(COLUMNS_LARGE) }
            row("") { cell(aboutKey).align(AlignX.FILL) }
            row("Model:") {
                cell(model).align(AlignX.FILL).resizableColumn()
                cell(getModels)
            }
            row("") { cell(test).comment("Asks the model to say hello. No code is sent.") }
            row("") { cell(result).align(AlignX.FILL) }
        }.also { rows ->
            fun show() = rows.visible(provider.selectedItem != Provider.NONE)
            show()
            provider.addActionListener { show(); switch(); describe() }
        }
    }

    init {
        url.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                describe()
                if (!keyTyped) fillKey()
            }
        })
        url.addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) = loadKey()
        })
        key.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                if (!filling) keyTyped = true
            }
        })
        getModels.addActionListener { check(getModels, ::listModels) }
        test.addActionListener { check(test, ::tryModel) }
        describe()
    }

    private val server get() = ServerAddress.of(settings.address(shown, url.text))
    private val keyText get() = String(key.password).trim()
    private val modelText get() = (model.editor.item as? String).orEmpty().trim()

    private fun fields(of: Provider): Fields = if (of == shown) Fields(url.text.trim(), modelText) else aside[of] ?: Fields(settings.url(of), settings.model(of))

    fun isModified(): Boolean = provider.selectedItem != settings.state.provider ||
        SERVERS.any { of -> fields(of).let { it.url != settings.url(of) || it.model != settings.model(of) } } ||
        keyTyped && keyText != server?.let { savedKeys[it.origin] }.orEmpty()

    fun reset() {
        provider.selectedItem = settings.state.provider
        keyTyped = false
        aside.clear()
        settings.state.provider.takeIf { it != Provider.NONE }?.let { shown = it }
        fill(Fields(settings.url(shown), settings.model(shown)))
        result.text = ""
        fillKey()
        loadKey()
    }

    fun apply() {
        val chosen = provider.selectedItem as Provider
        if (chosen != Provider.NONE) settings.addressProblem(shown, url.text)?.let { throw ConfigurationException(it, "Review Buddy AI") }
        for (of in SERVERS) {
            // Of the ones not chosen, an address that can't be used is dropped: there may be a key in it
            val typed = fields(of)
            if (typed.url.isEmpty() || ServerAddress.of(typed.url) != null) settings.remember(of, typed.url, typed.model)
        }
        settings.state.provider = chosen
        aside.clear()
        fill(Fields(settings.url(shown), settings.model(shown)))
        val to = server
        val newKey = keyText.takeIf { keyTyped }
        keyTyped = false
        if (to != null && newKey != null) savedKeys[to.origin] = newKey
        background({
            if (to != null && newKey != null) settings.setKey(to, newKey)
            ApplicationManager.getApplication().messageBus.syncPublisher(AiSettings.CHANGED).run()
        }) { loadKey() }
    }

    override fun dispose() {
        disposed = true
        check?.cancelled = true
    }

    // The provider

    /** Shows the chosen provider's address and model, and keeps the other's for when it is chosen again. */
    private fun switch() {
        val to = provider.selectedItem as Provider
        if (to == Provider.NONE || to == shown) return
        check?.let {
            it.cancelled = true
            finish("")
        }
        val next = fields(to)
        aside[shown] = Fields(url.text.trim(), modelText)
        aside.remove(to)
        shown = to
        keyTyped = false
        result.text = ""
        model.model = DefaultComboBoxModel()
        fill(if (to == Provider.CLAUDE && next.model.isEmpty()) Fields(next.url, ClaudeApi.SUGGESTED_MODEL) else next)
        fillKey()
        loadKey()
    }

    private fun fill(with: Fields) {
        url.text = with.url
        model.selectedItem = with.model
    }

    /** What to enter, and what an empty field means; follows what is typed. */
    private fun describe() {
        warning.isVisible = provider.selectedItem != Provider.NONE && server?.unencrypted == true
        if (shown != Provider.CLAUDE) {
            aboutUrl.text = "LM Studio: http://localhost:1234/v1 · Ollama: http://localhost:11434/v1 · or your company's gateway"
            aboutKey.text = "Leave it empty if the server needs none. $KEPT"
            return
        }
        val empty = settings.address(Provider.CLAUDE, "")
        aboutUrl.text = "Empty means $empty${if (empty == ClaudeApi.ADDRESS) " (or ${AiSettings.BASE_URL}, when that is set)" else ", from ${AiSettings.BASE_URL}"}." +
            " The code you send goes there and each question costs a little: use it only for code your employer or client allows to go there."
        val to = server
        aboutKey.text = "Empty means the key in ${AiSettings.API_KEY}, which " + when {
            !settings.hasEnvironmentKey() -> "is not set."
            to != null && settings.environmentKey(Provider.CLAUDE, to) == null -> "is set, but not used for this address: it belongs to $empty."
            else -> "is set. It is only sent to $empty."
        } + " A key entered here is used instead. $KEPT"
    }

    // The key

    /** Shows the saved key of the server in the address field: another server's never stays there. */
    private fun fillKey() {
        filling = true
        key.text = server?.let { savedKeys[it.origin] }.orEmpty()
        filling = false
    }

    private fun loadKey() {
        val from = server ?: return
        if (from.origin in savedKeys) return
        background({ settings.key(from) }) { found ->
            savedKeys.putIfAbsent(from.origin, found)
            if (!keyTyped) fillKey()
        }
    }

    // Get Models and Test

    /** Runs [work] with the server as typed; meanwhile [button] cancels it. */
    private fun check(button: JButton, work: (ModelServer, String, () -> Boolean) -> Found) {
        check?.let {
            it.cancelled = true
            finish("Cancelled.")
            return
        }
        settings.addressProblem(shown, url.text)?.let { result.text = it; return }
        val to = server!!
        val by = shown
        val typed = keyText.takeIf { keyTyped }
        val model = modelText
        val mine = Check(button)
        check = mine
        button.text = CANCEL
        (if (button === test) getModels else test).isEnabled = false
        result.text = "Waiting for ${to.shortName}…"
        background({
            try {
                work(ModelServer(to, (typed ?: settings.key(to))?.takeIf(String::isNotEmpty) ?: settings.environmentKey(by, to), provider = by), model) { mine.cancelled }
            } catch (e: ServerProblem) {
                Found(e.message!!)
            } catch (_: CancellationException) {
                Found("Cancelled.")
            }
        }) { found ->
            if (check === mine) {
                found.models?.let(::offer)
                finish(found.message)
            }
        }
    }

    private fun finish(message: String) {
        check = null
        getModels.text = GET_MODELS
        test.text = TEST
        getModels.isEnabled = true
        test.isEnabled = true
        result.text = message
    }

    /** @param models the server's list, when it gave one */
    private class Found(val message: String, val models: List<String>? = null)

    private fun listModels(server: ModelServer, @Suppress("UNUSED_PARAMETER") model: String, cancelled: () -> Boolean): Found {
        val models = server.models(cancelled)
        return Found("The server has ${count(models)}.", models)
    }

    private fun tryModel(server: ModelServer, model: String, cancelled: () -> Boolean): Found {
        val models = try {
            server.models(cancelled)
        } catch (e: ServerProblem) {
            // Some gateways have no list; the question below shows whether the rest is right
            if (e.status != 404 && e.status != 405 || model.isEmpty()) throw e
            null
        }
        if (model.isEmpty()) return Found("The server answers and has ${count(models.orEmpty())}. Pick a model, then test again.", models)
        val start = System.nanoTime()
        val said = StringBuilder()
        val answer = try {
            server.ask(model, "Say hello in one short sentence.", cancelled) { said.append(it) }
        } catch (e: ServerProblem) {
            return Found(e.message!!, models)
        }
        val by = answer.model
        // "gpt-4o" answering as "gpt-4o-2024-08-06" is the same model
        val other = by != null && !by.contains(model, ignoreCase = true) && !model.contains(by, ignoreCase = true)
        val time = ServerProblems.duration((System.nanoTime() - start) / 1_000_000_000)
        return Found("It works: ${by ?: model} answered in $time: ${said.trim()}" + (if (other) "\nThe server answered with \"$by\", not \"$model\"." else ""), models)
    }

    private fun count(models: List<String>) = "${models.size} ${if (models.size == 1) "model" else "models"}"

    /** Fills the list and keeps what is typed. */
    private fun offer(models: List<String>) {
        val typed = modelText
        model.model = DefaultComboBoxModel(models.toTypedArray())
        model.selectedItem = typed
    }

    /** [work] off the UI thread, then [show] on it, also under the modal Settings dialog. */
    private fun <T> background(work: () -> T, show: (T) -> Unit) {
        loading++
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            val done = runCatching(work)
            application.invokeLater({
                loading--
                if (!disposed) done.onSuccess(show)
            }, ModalityState.any())
            done.getOrThrow()
        }
    }

    private fun text(text: String) = JBTextArea(text).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        font = JBUI.Fonts.label()
    }

    private companion object {
        val SERVERS = listOf(Provider.OPENAI_COMPATIBLE, Provider.CLAUDE)
        const val KEPT = "It is kept in IntelliJ's password store, for this server only."
        const val GET_MODELS = "Get Models"
        const val TEST = "Test"
        const val CANCEL = "Cancel"
    }
}
