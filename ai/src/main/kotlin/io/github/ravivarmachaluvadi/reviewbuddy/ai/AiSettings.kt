package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.EnvironmentUtil
import com.intellij.util.messages.Topic

/** No `toString` of its own: the settings file would then have the label, and a new wording would lose the setting. */
enum class Provider(val label: String, internal val api: ModelApi?) {
    NONE("None", null),
    OPENAI_COMPATIBLE("OpenAI-compatible server", OpenAiApi),
    CLAUDE("Claude", ClaudeApi),
}

/**
 * Where a question goes. Not a data class: its text would have the key in it, and texts end up in logs.
 *
 * @param keyFromEnvironment the key is the one in ANTHROPIC_API_KEY, not one saved in the settings
 */
class Target(
    val server: ServerAddress,
    val model: String,
    val key: String?,
    val provider: Provider = Provider.OPENAI_COMPATIBLE,
    val keyFromEnvironment: Boolean = false,
) {
    override fun toString() = "$model at ${server.url}"
}

/** Who answers. The key is in IntelliJ's password store, never here. */
@Service(Service.Level.APP)
@State(name = "ReviewBuddyAI", storages = [Storage("reviewBuddyAi.xml", roamingType = RoamingType.DISABLED)])
class AiSettings : SimplePersistentStateComponent<AiSettings.Options>(Options()) {

    class Options : BaseState() {
        var provider by enum(Provider.NONE)
        var url by string()
        var model by string()

        /** Empty: see [AiSettings.address]. */
        var claudeUrl by string()
        var claudeModel by string()
    }

    /** The variables Claude Code reads. The tests put their own here, never this computer's. */
    internal var environment: (String) -> String? = EnvironmentUtil::getValue

    /** Null until a provider, a usable address and a model are set. Reads the password store, so not on the UI thread. */
    fun target(): Target? {
        val provider = state.provider
        if (provider == Provider.NONE) return null
        val server = ServerAddress.of(address(provider, url(provider))) ?: return null
        val model = model(provider).takeIf(String::isNotBlank) ?: return null
        val saved = key(server)
        val key = saved ?: environmentKey(provider, server)
        return Target(server, model, key, provider, keyFromEnvironment = saved == null && key != null)
    }

    fun url(provider: Provider): String = (if (provider == Provider.CLAUDE) state.claudeUrl else state.url).orEmpty()

    fun model(provider: Provider): String = (if (provider == Provider.CLAUDE) state.claudeModel else state.model).orEmpty()

    /** The address meant by [typed]. An empty one means, for Claude, the one in ANTHROPIC_BASE_URL or else Anthropic's. */
    fun address(provider: Provider, typed: String): String =
        if (provider == Provider.CLAUDE && typed.isBlank()) variable(BASE_URL) ?: ClaudeApi.ADDRESS else typed

    /** What is wrong with the address meant by [typed]; null when nothing is. */
    fun addressProblem(provider: Provider, typed: String): String? {
        val problem = ServerAddress.problem(address(provider, typed)) ?: return null
        return if (provider == Provider.CLAUDE && typed.isBlank()) "$BASE_URL can't be used: $problem" else problem
    }

    /**
     * The key in ANTHROPIC_API_KEY, if it is meant for [server]: the one in ANTHROPIC_BASE_URL, or else Anthropic's. An
     * address typed in the settings must not get a key that was set up for another one.
     */
    fun environmentKey(provider: Provider, server: ServerAddress): String? =
        if (provider == Provider.CLAUDE && ServerAddress.of(address(provider, ""))?.origin == server.origin) variable(API_KEY) else null

    fun hasEnvironmentKey(): Boolean = variable(API_KEY) != null

    private fun variable(name: String): String? = environment(name)?.trim()?.takeIf(String::isNotEmpty)

    /** Not on the UI thread, like [setKey]. */
    fun key(server: ServerAddress): String? = PasswordSafe.instance.getPassword(place(server))?.takeIf(String::isNotEmpty)

    fun setKey(server: ServerAddress, key: String?) =
        PasswordSafe.instance.set(place(server), key?.trim()?.takeIf(String::isNotEmpty)?.let { Credentials(USER, it) })

    fun set(provider: Provider, url: String, model: String) {
        state.provider = provider
        if (provider != Provider.NONE) remember(provider, url, model)
    }

    /** The address and model of [provider], whether it is the chosen one or not. */
    fun remember(provider: Provider, url: String, model: String) {
        val tidy = ServerAddress.of(url)?.url ?: url.trim()
        if (provider == Provider.CLAUDE) {
            state.claudeUrl = tidy
            state.claudeModel = model.trim()
        } else {
            state.url = tidy
            state.model = model.trim()
        }
    }

    /** One key per server, so a key never goes to another server because the address was changed. */
    private fun place(server: ServerAddress) = CredentialAttributes(generateServiceName("Review Buddy AI", server.origin), USER)

    companion object {
        private const val USER = "API key"
        const val BASE_URL = "ANTHROPIC_BASE_URL"
        const val API_KEY = "ANTHROPIC_API_KEY"

        /** After the settings changed, on whatever thread changed them. */
        val CHANGED: Topic<Runnable> = Topic.create("Review Buddy AI settings", Runnable::class.java)

        fun getInstance(): AiSettings = service()
    }
}
