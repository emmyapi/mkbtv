package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.profile.ProfileScopedCredentialStore
import com.nuvio.tv.core.profile.ProtectedProfilePreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SegmentCredentials @Inject constructor(@ApplicationContext context: Context) : ProfileScopedCredentialStore {
    private val store = ProtectedProfilePreferences(context, "theintrodb_credentials", "mkbtv.theintrodb")
    fun read(profileId: Int): String? = store.read(profileId)
    fun save(profileId: Int, key: String) = store.write(profileId, key)
    override fun removeProfile(profileId: Int) = store.write(profileId, null)
    override fun clearAllProfiles() = store.clear()
}
