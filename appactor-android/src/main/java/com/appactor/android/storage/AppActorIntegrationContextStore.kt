package com.appactor.android.storage

import android.content.Context
import com.appactor.android.backend.client.AppActorBackendJson
import com.appactor.android.cache.AppActorCacheResource
import com.appactor.android.models.AppActorError
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeystoreKmsClient
import com.google.crypto.tink.integration.android.SharedPrefKeysetReader
import com.google.crypto.tink.integration.android.SharedPrefKeysetWriter
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.Base64
import java.util.Locale
import java.util.UUID

@Serializable
internal data class AppActorIntegrationConsentRecord(
    val decision: String,
    val policyVersion: String? = null,
    val version: Int = 0,
)

@Serializable
internal data class AppActorIntegrationIdentifierVersionRecord(
    val scopeKind: String,
    val scopeId: String,
    val key: String,
    val serverVersion: Int,
    val clientSeq: Long,
    val state: String,
)

@Serializable
internal data class AppActorIntegrationNarrowingSessionMetadata(
    val appUserId: String,
    val installId: String,
    val sessionId: String,
)

@Serializable
internal data class AppActorIntegrationContextMetadata(
    val nextClientSeq: Long = 0L,
    val sessionId: String? = null,
    val sessionAppUserId: String? = null,
    val sessionEnvironment: String? = null,
    val contextSeeded: Boolean = false,
    val sessionedUserIds: Set<String> = emptySet(),
    val consents: Map<String, AppActorIntegrationConsentRecord> = emptyMap(),
    // Retained only for backward-compatible deserialization and migrated on load.
    val localDeniedPurposes: Set<String> = emptySet(),
    val localDeniedPurposesByUser: Map<String, Set<String>> = emptyMap(),
    val identifierVersions: Map<String, AppActorIntegrationIdentifierVersionRecord> = emptyMap(),
    val narrowingSession: AppActorIntegrationNarrowingSessionMetadata? = null,
) {
    fun localDeniedPurposesFor(appUserId: String): Set<String> =
        localDeniedPurposesByUser[appUserId].orEmpty()

    fun withAddedLocalDeniedPurposes(
        appUserId: String,
        purposes: Set<String>,
    ): AppActorIntegrationContextMetadata {
        if (purposes.isEmpty()) return this
        val next = localDeniedPurposesFor(appUserId) + purposes
        return copy(localDeniedPurposesByUser = localDeniedPurposesByUser + (appUserId to next))
    }

    fun withRemovedLocalDeniedPurpose(
        appUserId: String,
        purpose: String,
    ): AppActorIntegrationContextMetadata {
        val current = localDeniedPurposesByUser[appUserId] ?: return this
        if (purpose !in current) return this
        val next = current - purpose
        val nextMap = if (next.isEmpty()) {
            localDeniedPurposesByUser - appUserId
        } else {
            localDeniedPurposesByUser + (appUserId to next)
        }
        return copy(localDeniedPurposesByUser = nextMap)
    }

    fun migrateLegacyLocalDenials(): AppActorIntegrationContextMetadata {
        if (localDeniedPurposes.isEmpty()) return this
        val migrated = if (sessionAppUserId != null) {
            val merged = localDeniedPurposesByUser[sessionAppUserId].orEmpty() + localDeniedPurposes
            localDeniedPurposesByUser + (sessionAppUserId to merged)
        } else {
            localDeniedPurposesByUser
        }
        return copy(
            localDeniedPurposes = emptySet(),
            localDeniedPurposesByUser = migrated,
        )
    }
}

@Serializable
internal data class AppActorPendingIntegrationCommand(
    val operationId: String,
    val kind: String,
    val appUserId: String,
    val installId: String,
    val environment: String,
    val sessionId: String? = null,
    val scopeKind: String? = null,
    val scopeId: String? = null,
    val key: String? = null,
    val value: String? = null,
    val clientSeq: Long? = null,
    val expectedServerVersion: Int? = null,
    val expectedConsentVersion: Int? = null,
    val observedAt: String? = null,
    val purpose: String? = null,
    val decision: String? = null,
    val policyVersion: String? = null,
    val expectedVersion: Int? = null,
) {
    val isNarrowingEligible: Boolean
        get() = kind == "clear_identifier" || (kind == "set_consent" && decision == "denied")

    override fun toString(): String {
        return "AppActorPendingIntegrationCommand(operationId=$operationId, kind=$kind, key=$key, purpose=$purpose, value=<redacted>)"
    }
}

internal interface AppActorIntegrationContextStore {
    val cachedInstallId: String?
    fun ensureInstallId(): String
    fun loadMetadata(): AppActorIntegrationContextMetadata
    fun saveMetadata(metadata: AppActorIntegrationContextMetadata)
    fun loadActiveProof(): String?
    fun saveActiveProof(proof: String?)
    fun loadNarrowingProof(): String?
    fun saveNarrowingProof(proof: String?)
    fun loadPendingQueue(): List<AppActorPendingIntegrationCommand>
    fun savePendingQueue(commands: List<AppActorPendingIntegrationCommand>)
    fun loadNarrowingQueue(): List<AppActorPendingIntegrationCommand>
    fun saveNarrowingQueue(commands: List<AppActorPendingIntegrationCommand>)
    fun wipe()
}

internal class AppActorEncryptedIntegrationContextStore(
    context: Context,
    apiKey: String,
    directory: File = AppActorProjectStorage.open(context, apiKey),
    private val aeadProvider: () -> Aead = { defaultKeystoreAead(context.applicationContext, apiKey) },
) : AppActorIntegrationContextStore {

    private val lock = Any()
    private val scopeHash = AppActorCacheResource.apiKeyScopeHash(apiKey)
    private val preferences = context.appActorPreferences(
        name = PREFS_NAME,
        directory = directory,
        shouldMigrateKey = { false },
        quarantineCorrupt = false,
    )

    @Volatile
    private var cachedInstallIdValue: String? = runCatching {
        preferences.getString(KEY_INSTALL_ID, null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    @Volatile
    private var cachedAead: Aead? = null

    override val cachedInstallId: String?
        get() = cachedInstallIdValue

    override fun ensureInstallId(): String = synchronized(lock) {
        cachedInstallIdValue?.let { return it }
        val existing = preferences.getString(KEY_INSTALL_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null) {
            cachedInstallIdValue = existing
            return existing
        }
        val generated = "inst_${UUID.randomUUID().toString().lowercase(Locale.ROOT)}"
        preferences.edit().putString(KEY_INSTALL_ID, generated).apply()
        cachedInstallIdValue = generated
        return generated
    }

    override fun loadMetadata(): AppActorIntegrationContextMetadata = synchronized(lock) {
        val raw = preferences.getString(KEY_METADATA, null) ?: return AppActorIntegrationContextMetadata()
        val decoded = runCatching {
            AppActorBackendJson.instance.decodeFromString(
                AppActorIntegrationContextMetadata.serializer(),
                raw,
            )
        }.getOrElse { return AppActorIntegrationContextMetadata() }
        return decoded.migrateLegacyLocalDenials()
    }

    override fun saveMetadata(metadata: AppActorIntegrationContextMetadata) = synchronized(lock) {
        val encoded = AppActorBackendJson.instance.encodeToString(
            AppActorIntegrationContextMetadata.serializer(),
            metadata,
        )
        preferences.edit().putString(KEY_METADATA, encoded).apply()
    }

    override fun loadActiveProof(): String? = synchronized(lock) {
        decryptString(KEY_ACTIVE_PROOF_CT, aad("proof"))
    }

    override fun saveActiveProof(proof: String?) = synchronized(lock) {
        encryptString(KEY_ACTIVE_PROOF_CT, proof, aad("proof"))
    }

    override fun loadNarrowingProof(): String? = synchronized(lock) {
        decryptString(KEY_NARROWING_PROOF_CT, aad("narrowing-proof"))
    }

    override fun saveNarrowingProof(proof: String?) = synchronized(lock) {
        encryptString(KEY_NARROWING_PROOF_CT, proof, aad("narrowing-proof"))
    }

    override fun loadPendingQueue(): List<AppActorPendingIntegrationCommand> = synchronized(lock) {
        loadEncryptedCommands(KEY_PENDING_QUEUE_CT, aad("queue"))
    }

    override fun savePendingQueue(commands: List<AppActorPendingIntegrationCommand>) = synchronized(lock) {
        saveEncryptedCommands(KEY_PENDING_QUEUE_CT, commands, aad("queue"))
    }

    override fun loadNarrowingQueue(): List<AppActorPendingIntegrationCommand> = synchronized(lock) {
        loadEncryptedCommands(KEY_NARROWING_QUEUE_CT, aad("narrowing-queue"))
    }

    override fun saveNarrowingQueue(commands: List<AppActorPendingIntegrationCommand>) = synchronized(lock) {
        saveEncryptedCommands(KEY_NARROWING_QUEUE_CT, commands, aad("narrowing-queue"))
    }

    override fun wipe() = synchronized(lock) {
        cachedInstallIdValue = null
        preferences.edit().clear().apply()
    }

    private fun loadEncryptedCommands(
        prefKey: String,
        associatedData: ByteArray,
    ): List<AppActorPendingIntegrationCommand> {
        val plaintext = decryptString(prefKey, associatedData) ?: return emptyList()
        return try {
            AppActorBackendJson.instance.decodeFromString(
                ListSerializer(AppActorPendingIntegrationCommand.serializer()),
                plaintext,
            )
        } catch (error: Exception) {
            throw AppActorError.Unknown("Failed to decode encrypted integration queue.", error)
        }
    }

    private fun saveEncryptedCommands(
        prefKey: String,
        commands: List<AppActorPendingIntegrationCommand>,
        associatedData: ByteArray,
    ) {
        if (commands.isEmpty()) {
            preferences.edit().remove(prefKey).apply()
            return
        }
        val encoded = AppActorBackendJson.instance.encodeToString(
            ListSerializer(AppActorPendingIntegrationCommand.serializer()),
            commands,
        )
        encryptString(prefKey, encoded, associatedData)
    }

    private fun encryptString(
        prefKey: String,
        plaintext: String?,
        associatedData: ByteArray,
    ) {
        if (plaintext == null) {
            preferences.edit().remove(prefKey).apply()
            return
        }
        val aead = requireAead()
        val ciphertext = try {
            aead.encrypt(plaintext.toByteArray(Charsets.UTF_8), associatedData)
        } catch (error: Exception) {
            throw AppActorError.Unknown("Failed to encrypt integration context data.", error)
        }
        val encoded = Base64.getEncoder().encodeToString(ciphertext)
        preferences.edit().putString(prefKey, encoded).apply()
    }

    private fun decryptString(
        prefKey: String,
        associatedData: ByteArray,
    ): String? {
        val encoded = preferences.getString(prefKey, null) ?: return null
        val aead = requireAead()
        return try {
            val ciphertext = Base64.getDecoder().decode(encoded)
            aead.decrypt(ciphertext, associatedData).toString(Charsets.UTF_8)
        } catch (error: Exception) {
            throw AppActorError.Unknown("Failed to decrypt integration context data.", error)
        }
    }

    private fun requireAead(): Aead {
        cachedAead?.let { return it }
        return try {
            aeadProvider().also { cachedAead = it }
        } catch (error: AppActorError) {
            throw error
        } catch (error: Exception) {
            throw AppActorError.Unknown("Failed to initialize encrypted integration storage.", error)
        }
    }

    private fun aad(purpose: String): ByteArray =
        "appactor:integration:$purpose:v1:$scopeHash".toByteArray(Charsets.UTF_8)

    private companion object {
        const val PREFS_NAME = "appactor_integration_context"
        const val KEY_INSTALL_ID = "integration_install_id"
        const val KEY_METADATA = "integration_metadata"
        const val KEY_ACTIVE_PROOF_CT = "integration_active_proof_ct"
        const val KEY_NARROWING_PROOF_CT = "integration_narrowing_proof_ct"
        const val KEY_PENDING_QUEUE_CT = "integration_pending_queue_ct"
        const val KEY_NARROWING_QUEUE_CT = "integration_narrowing_queue_ct"

        val KEYSET_LOCK = Any()

        fun defaultKeystoreAead(context: Context, apiKey: String): Aead = synchronized(KEYSET_LOCK) {
            val scope = AppActorCacheResource.apiKeyScopeHash(apiKey)
            AeadConfig.register()
            val keysetName = "appactor_integration_keyset_$scope"
            val prefFileName = "appactor_integration_keyset_prefs_$scope"
            val masterKeyUri = "android-keystore://appactor_integration_master_key_$scope"
            val prefs = context.getSharedPreferences(prefFileName, Context.MODE_PRIVATE)
            val keysetExists = prefs.contains(keysetName)
            // Require a verified Android Keystore master key and read/write the encrypted keyset
            // directly so Tink can never silently fall back to plaintext keyset storage.
            val masterAead = if (keysetExists) {
                AndroidKeystoreKmsClient().getAead(masterKeyUri)
            } else {
                AndroidKeystoreKmsClient.getOrGenerateNewAeadKey(masterKeyUri)
            }
            val keysetHandle = if (keysetExists) {
                KeysetHandle.read(
                    SharedPrefKeysetReader(context, keysetName, prefFileName),
                    masterAead,
                )
            } else {
                KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).also { handle ->
                    handle.write(
                        SharedPrefKeysetWriter(context, keysetName, prefFileName),
                        masterAead,
                    )
                }
            }
            return keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }
}
