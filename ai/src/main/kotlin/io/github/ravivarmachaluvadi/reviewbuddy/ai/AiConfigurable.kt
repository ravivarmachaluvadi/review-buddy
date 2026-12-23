package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.options.Configurable
import javax.swing.JComponent

/** Settings › Tools › Review Buddy AI. */
class AiConfigurable : Configurable {

    private var form: AiSettingsForm? = null

    override fun getDisplayName() = "Review Buddy AI"

    override fun createComponent(): JComponent = AiSettingsForm().also { form = it }.component

    override fun isModified() = form?.isModified() == true

    override fun reset() = form?.reset() ?: Unit

    override fun apply() = form?.apply() ?: Unit

    override fun disposeUIResources() {
        form?.dispose()
        form = null
    }

    companion object {
        const val ID = "ReviewBuddyAI.Settings"
    }
}
