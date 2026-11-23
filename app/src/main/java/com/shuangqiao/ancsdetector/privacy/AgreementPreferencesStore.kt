package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.device.StringPreferences

interface AgreementPreferencesStore {
    fun isCurrentVersionAccepted(): Boolean
    fun acceptCurrentVersion()
}

class PreferencesAgreementPreferencesStore(
    private val preferences: StringPreferences,
) : AgreementPreferencesStore {
    override fun isCurrentVersionAccepted(): Boolean =
        preferences.getString(KEY_ACCEPTED_VERSION) == CURRENT_VERSION

    override fun acceptCurrentVersion() {
        preferences.putString(KEY_ACCEPTED_VERSION, CURRENT_VERSION)
    }

    private companion object {
        const val KEY_ACCEPTED_VERSION = "accepted_agreement_version"
        const val CURRENT_VERSION = "1"
    }
}
